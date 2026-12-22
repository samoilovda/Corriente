package com.corriente.data.desktop

import com.corriente.data.backup.BackupPayload
import com.corriente.data.backup.BackupRepository
import com.corriente.data.db.AppDatabase
import com.corriente.data.db.dao.AccountDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.BudgetRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.sync.FileSyncFolder
import com.corriente.data.sync.SyncEngine
import com.corriente.data.sync.SyncFolder
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlin.random.Random
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

/**
 * S5 (docs/SYNC_DESIGN.md §7): снимки и очистка папки. Три устройства на JVM, общее время `now` подменяется, чтобы
 * «прожить» 91 день за миг.
 */
class SyncCleanupTest {

    @get:Rule val tmp = TemporaryFolder()

    private val rub = CurrencyCode("RUB")
    private val day = 24L * 60 * 60 * 1000
    private var now = 1_700_000_000_000L
    private val opened = mutableListOf<AppDatabase>()
    private lateinit var root: File

    /** Папка глазами устройства, до которого Syncthing ещё не донёс [hidden]. */
    private class LateFolder(private val real: SyncFolder, val hidden: MutableSet<String> = mutableSetOf()) : SyncFolder by real {
        override fun list(dir: String) = real.list(dir).filter { "$dir/$it" !in hidden }
        override fun read(path: String) = if (path in hidden) null else real.read(path)
    }

    private inner class Device(val name: String) {
        val db: AppDatabase = DesktopDatabase.inMemory().also { opened += it }
        val folder = LateFolder(FileSyncFolder(root))
        val engine = SyncEngine(db, folder) { now }
        val accounts = AccountRepository(db.accountDao())
        val categories = CategoryRepository(db.categoryDao())
        val txns = TxnRepository(db.txnDao(), db.accountDao())
        val budgets = BudgetRepository(db.budgetDao())
        var id: String = ""

        suspend fun join(primary: Boolean) {
            engine.enable(name, primary = primary, baseline = primary)
            engine.sync()
            id = engine.deviceId()!!
        }

        /** Одна правка и обмен — каждая даёт отдельный файл в `changes/<id>`. */
        suspend fun addExpense(accountId: String, minor: Long) {
            txns.addExpense(accountId, Money(Minor(minor), rub), null, LocalDate.of(2026, 10, 1))
            now += 1_000
            engine.sync()
        }

        fun files(): List<String> = File(root, "changes/$id").list()?.filter { !it.startsWith(".") }.orEmpty().sorted()
    }

    @Before
    fun setUp() {
        root = tmp.newFolder("sync")
    }

    @After
    fun tearDown() = opened.forEach { it.close() }

    private suspend fun state(db: AppDatabase): BackupPayload {
        val p = BackupRepository(db).buildPayload()
        // Порядок строк в таблицах не важен, время выгрузки и настройки устройства — тоже.
        return p.copy(
            exportedAt = 0,
            accounts = p.accounts.sortedBy { it.id }, categories = p.categories.sortedBy { it.id },
            transactions = p.transactions.sortedBy { it.id }, budgets = p.budgets.sortedBy { it.id },
            recurrences = p.recurrences.sortedBy { it.id }, importBatches = p.importBatches.sortedBy { it.id },
            importAliases = p.importAliases.sortedBy { it.toString() }, currencies = p.currencies.sortedBy { it.code },
            appSettings = p.appSettings.sortedBy { it.key },
        )
    }

    private suspend fun settle(devices: List<Device>) {
        repeat(30) {
            var busy = false
            devices.forEach { d ->
                val r = d.engine.sync()
                now += 10
                if (r.exported > 0 || r.applied > 0 || r.refused > 0) busy = true
            }
            if (!busy) return
        }
        throw AssertionError("devices never went quiet")
    }

    private suspend fun assertSame(devices: List<Device>) {
        settle(devices)
        val first = state(devices.first().db)
        devices.drop(1).forEach {
            val other = state(it.db)
            if (first != other) {
                val sections = mapOf<String, (BackupPayload) -> List<Any>>(
                    "accounts" to { p -> p.accounts }, "categories" to { p -> p.categories }, "transactions" to { p -> p.transactions },
                    "budgets" to { p -> p.budgets }, "appSettings" to { p -> p.appSettings },
                )
                val diff = sections.mapNotNull { (name, get) ->
                    val onlyFirst = get(first) - get(other).toSet()
                    val onlyOther = get(other) - get(first).toSet()
                    if (onlyFirst.isEmpty() && onlyOther.isEmpty()) null
                    else "$name:\n  ${devices.first().name}: $onlyFirst\n  ${it.name}: $onlyOther"
                }
                throw AssertionError("${it.name} differs from ${devices.first().name}:\n${diff.joinToString("\n")}")
            }
        }
        devices.forEach {
            assertTrue(BackupRepository.validate(BackupRepository(it.db).buildPayload()).isEmpty())
            assertTrue(it.db.syncDao().deferred().isEmpty())
        }
    }

    @Test
    fun ownFilesAreDeletedOnlyAfterEveryoneAppliedThem() = runBlocking {
        val a = Device("a"); val b = Device("b"); val c = Device("c")
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        a.join(primary = true); b.join(primary = false); c.join(primary = false)
        repeat(5) { a.addExpense(cash.id, 100L + it) }
        b.engine.sync(); c.engine.sync()           // обе карточки: «видел до последнего файла a»
        val firstBatch = a.files()
        assertTrue(firstBatch.size >= 5)

        repeat(3) { a.addExpense(cash.id, 500L + it) }
        b.engine.sync()                            // b применил всё, c — нет
        val before = a.files()
        val result = a.engine.cleanup()
        val after = a.files()
        assertTrue("c ещё не применил новые файлы — их удалять нельзя", result.deletedFiles > 0 && after.isNotEmpty())
        assertTrue(after.size < before.size)
        // не удалён ни один файл, которого c ещё не видел: новые 3 + последний обмен
        assertTrue(after.containsAll(before.takeLast(3)))

        c.engine.sync(); b.engine.sync(); a.engine.sync()
        val again = a.engine.cleanup()
        assertTrue(again.deletedFiles > 0)
        assertTrue("после того как все применили — файлов почти не остаётся", a.files().size <= 1)
        assertSame(listOf(a, b, c))
    }

    @Test
    fun newDeviceJoinsAfterCleanupThroughSnapshot() = runBlocking {
        val a = Device("a"); val b = Device("b"); val d = Device("d")
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        a.join(primary = true); b.join(primary = false)
        repeat(6) { a.addExpense(cash.id, 100L + it) }
        b.categories.create("Такси", CategoryKind.EXPENSE, null, 0)
        b.engine.sync(); a.engine.sync(); b.engine.sync()
        a.engine.cleanup(); b.engine.cleanup()
        assertTrue("файлы a убраны", a.files().size <= 1)

        d.join(primary = false)                    // файлов нет — только снимки
        a.addExpense(cash.id, 999)                 // и хвост после снимка
        assertSame(listOf(a, b, d))
        assertEquals(7, d.txns.observeAll().first().size)
        assertTrue(File(root, "snapshots/${a.id}.json").isFile)
    }

    @Test
    fun deviceAbsentFor91DaysDoesNotBlockCleanupAndRejoinsThroughSnapshot() = runBlocking {
        val a = Device("a"); val b = Device("b"); val c = Device("c")
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        a.join(primary = true); b.join(primary = false); c.join(primary = false)
        a.addExpense(cash.id, 1); b.engine.sync(); c.engine.sync()

        now += 91 * day                            // c пропал на 91 день
        repeat(4) { a.addExpense(cash.id, 10L + it) }
        b.engine.sync(); a.engine.sync(); b.engine.sync()
        val result = a.engine.cleanup()
        assertTrue("пропавший c не блокирует очистку", result.deletedFiles > 0)
        assertTrue(a.files().size <= 1)
        b.engine.cleanup()

        c.txns.addExpense(cash.id, Money(Minor(77), rub), null, LocalDate.of(2026, 10, 2)) // правка c, пока он «спал»
        assertSame(listOf(a, b, c))                // c вернулся: снимок + хвост
        assertEquals(6, c.txns.observeAll().first().size)
    }

    // Ревизия 22.12, №9: удаление, сделанное, пока устройства не было полгода.
    @Test
    fun deviceAbsentForHalfAYearLearnsAboutDeletions() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        a.join(primary = true); b.join(primary = false)
        a.addExpense(cash.id, 100)
        b.engine.sync()
        val gone = a.txns.observeAll().first().single()
        a.txns.deleteById(gone.id)
        a.engine.sync()
        // между очистками есть новые операции — каждая переписывает снимок
        repeat(3) { now += 91 * day; a.addExpense(cash.id, 5); a.engine.sync(); a.engine.cleanup() }
        assertTrue(a.files().size <= 1)
        assertSame(listOf(a, b))
        assertEquals(null, b.txns.getById(gone.id))
    }

    @Test
    fun randomOperationsWithRandomCleanupsConverge() = runBlocking {
        for (seed in 1..(System.getenv("SYNC_CLEANUP_SEEDS")?.toIntOrNull() ?: 8)) {
            val rnd = Random(seed)
            root = tmp.newFolder("sync-$seed")
            val devices = listOf(Device("a$seed"), Device("b$seed"), Device("c$seed"))
            val (a, b, c) = devices
            val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
            a.join(primary = true); b.join(primary = false); c.join(primary = false)
            repeat(120) { step ->
                now += rnd.nextLong(1, 5_000)
                val d = devices[rnd.nextInt(3)]
                runCatching {
                    when (rnd.nextInt(9)) {
                        0, 1, 2 -> d.txns.addExpense(cash.id, Money(Minor(rnd.nextLong(1, 10_000)), rub), null, LocalDate.of(2026, 10, 1 + rnd.nextInt(28)), "s$step")
                        3 -> d.txns.observeAll().first().randomOrNull(rnd)?.let { d.txns.deleteById(it.id) }
                        4 -> d.categories.create("К${rnd.nextInt(4)}", CategoryKind.EXPENSE, null, rnd.nextInt())
                        5 -> d.budgets.create(null, Money(Minor(rnd.nextLong(1, 1_000)), rub), LocalDate.of(2026, 10, 1))
                        6 -> d.engine.cleanup()
                        // иногда устройство надолго «засыпает»: время идёт, оно не обменивается
                        7 -> if (rnd.nextInt(10) == 0) now += 100 * day
                        else -> d.engine.sync()
                    }
                }.exceptionOrNull()?.let { if (it is com.corriente.data.sync.SyncIntegrityException) throw it }
            }
            assertSame(devices)
        }
    }

    @Test
    fun lateBatchIsAppliedAndOnlyContiguousBatchesAreAcknowledged() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        a.join(true); b.join(false)
        a.addExpense(cash.id, 11)
        val late = "changes/${a.id}/${a.files().last()}"
        assertTrue(b.folder.hidden.add(late))
        a.addExpense(cash.id, 12)
        now += day
        b.engine.sync()
        val seen = b.engine.devices().single { it.deviceId == b.id }.seen[a.id]
        assertEquals(1, b.txns.observeAll().first().size)
        assertEquals("3", b.db.appSettingDao().get("sync.received.${a.id}"))
        assertTrue(b.folder.hidden.remove(late))
        b.engine.sync()
        assertEquals(2, b.txns.observeAll().first().size)
        assertEquals(1L, seen)
        assertEquals("3", b.db.appSettingDao().get("sync.cursor.${a.id}"))
        assertEquals(null, b.db.appSettingDao().get("sync.received.${a.id}"))
    }

    @Test
    fun reconnectPreservesRemoteEditsAndDeletesAndExportsOfflineEdits() = runBlocking {
        val a = Device("a"); val b = Device("b")
        fun money() = Money(Minor(0), rub)
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, money(), 0)
        val card = a.accounts.create("Карта", rub, AccountKind.CARD, money(), 0)
        a.join(true)
        a.addExpense(cash.id, 11)
        b.join(false)
        val expense = b.txns.observeAll().first().single()
        val original = b.db.syncDao().meta("account", cash.id)
        b.engine.disable()
        assertTrue(!b.engine.isEnabled())
        assertTrue(b.db.syncDao().observeState().first()?.enabled == false)
        now += day
        a.accounts.update(cash.id, "Кошелёк", 0, null, true)
        a.txns.deleteById(expense.id)
        a.engine.sync()
        b.accounts.update(card.id, "Банк", 0, null, true)
        now += day
        assertEquals(listOf(card.id), b.db.syncDao().outbox().map { it.pk })
        b.engine.enable("b", primary = false, baseline = true)
        assertEquals(original, b.db.syncDao().meta("account", cash.id))
        b.engine.sync(); a.engine.sync()
        assertEquals(a.db.syncDao().meta("account", cash.id), b.db.syncDao().meta("account", cash.id))
        assertEquals("Кошелёк", b.accounts.getById(cash.id)?.name)
        assertEquals("Банк", a.accounts.getById(card.id)?.name)
        assertTrue(b.txns.observeAll().first().isEmpty())
    }

    @Test
    fun restoreCategoriesInReverseTreeOrder() = runBlocking {
        val db = Device("a").db
        val backup = BackupRepository(db)
        val parent = CategoryEntity("root", "Группа", CategoryKind.EXPENSE, color = 0, displayOrder = 3)
        db.categoryDao().insert(parent)
        db.categoryDao().insert(parent.copy(id = "child", name = "Подгруппа", parentId = "root", displayOrder = 2))
        val payload = backup.buildPayload()
        backup.restorePayload(payload)
        assertEquals("root", db.categoryDao().getById("child")?.parentId)
    }

    @Test
    fun currencyCannotChangeBetweenCheckAndInsert() = runBlocking {
        val a = Device("a")
        val cash = a.accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        val usd = CurrencyCode("USD")
        val change = async(start = CoroutineStart.LAZY) {
            runCatching { a.accounts.setCurrencyAndOpeningBalanceBeforeFirstUse(cash.id, usd, Money(Minor(0), usd)) }
        }
        val accounts = object : AccountDao by a.db.accountDao() {
            override suspend fun getById(id: String): AccountEntity? {
                val row = a.db.accountDao().getById(id)
                // Второй писатель успеет изменить валюту, только если первый отпустил соединение.
                change.start()
                withTimeoutOrNull(500) { change.await() }
                return row
            }
        }
        TxnRepository(a.db.txnDao(), accounts).addExpense(cash.id, Money(Minor(1), rub), null, LocalDate.now())
        change.await()
        assertEquals(rub, a.accounts.getById(cash.id)?.currency)
        assertTrue(BackupRepository.validate(BackupRepository(a.db).buildPayload()).isEmpty())
    }
}
