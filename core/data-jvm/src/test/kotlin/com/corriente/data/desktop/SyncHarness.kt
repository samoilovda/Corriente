package com.corriente.data.desktop

import androidx.room.useWriterConnection
import com.corriente.data.backup.BackupRepository
import com.corriente.data.db.AppDatabase
import com.corriente.data.db.dao.CategoryDao
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.model.Account
import com.corriente.data.model.Txn
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.BudgetRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.RecurrenceRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.sync.FileSyncFolder
import com.corriente.data.sync.SyncEngine
import com.corriente.data.sync.SyncFolder
import com.corriente.data.sync.SyncOutboxEntity
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

/** Несколько устройств на JVM с общей папкой и подменяемым временем — основа тестов синхронизации. */
abstract class SyncHarness {

    @get:Rule val tmp = TemporaryFolder()

    protected val rub = CurrencyCode("RUB")
    protected val today: LocalDate = LocalDate.of(2026, 10, 1)
    protected val hour = 3_600_000L
    /** Будущее относительно часов SQLite: время правок задаётся явно через [Device.stampEdits]. */
    protected var now = 4_000_000_000_000L
    protected lateinit var root: File
    private val opened = mutableListOf<AppDatabase>()

    protected inner class Device(val name: String, var folder: SyncFolder = FileSyncFolder(root)) {
        val db: AppDatabase = DesktopDatabase.inMemory().also { opened += it }
        val engine get() = SyncEngine(db, folder) { now }
        val accounts = AccountRepository(db.accountDao())
        val categoryDao: CategoryDao = db.categoryDao()
        val categories = CategoryRepository(db.categoryDao())
        val txns = TxnRepository(db.txnDao(), db.accountDao())
        val budgets = BudgetRepository(db.budgetDao())
        val recurrences = RecurrenceRepository(db.recurrenceDao(), db.txnDao())

        suspend fun account(name: String = "Нал"): Account =
            accounts.create(name, rub, AccountKind.CASH, Money(Minor(0), rub), 0)

        suspend fun anyAccount(): String = db.accountDao().observeAll().first().first().id

        suspend fun expense(accountId: String, minor: Long, category: String? = null): Txn =
            txns.addExpense(accountId, money(minor), category, today)

        suspend fun amount(id: String): Long? = (txns.getById(id) as Txn.Expense?)?.amount?.amount?.raw

        suspend fun setAmount(txn: Txn, minor: Long) =
            txns.updateEntry(txn.id, (txn as Txn.Expense).accountId, money(minor), txn.categoryId, today, null)

        suspend fun category(id: String, name: String, parent: String? = null) =
            categoryDao.insert(CategoryEntity(id = id, name = name, kind = CategoryKind.EXPENSE, parentId = parent, color = 0, displayOrder = 50))

        suspend fun move(id: String, parent: String?) {
            val c = requireNotNull(categoryDao.getById(id))
            categories.update(id, c.name, parent, c.color, c.icon)
        }

        suspend fun rename(id: String, name: String) {
            val c = requireNotNull(categoryDao.getById(id))
            categories.update(id, name, c.parentId, c.color, c.icon)
        }

        suspend fun join() { engine.enable(name, primary = false, baseline = engine.hasLocalData()); engine.sync() }

        suspend fun start() { engine.enable(name, primary = true, baseline = true); engine.sync() }

        /** Настоящий триггер берёт время SQLite; в тестах правкам, ждущим выгрузки, ставим время [now]. */
        suspend fun stampEdits() = exec("UPDATE sync_outbox SET changed_at = $now WHERE changed_at > ${SyncOutboxEntity.OLDEST}")

        suspend fun exec(sql: String) { db.useWriterConnection { c -> c.usePrepared(sql) { it.step() } } }

        suspend fun rows(sql: String): List<String> = db.useWriterConnection { c ->
            c.usePrepared(sql) { st ->
                buildList {
                    while (st.step()) add((0 until st.getColumnCount()).joinToString("|") { "${st.getColumnName(it)}=${if (st.isNull(it)) null else st.getText(it)}" })
                }
            }
        }
    }

    @Before
    fun createFolder() { root = tmp.newFolder() }

    @After
    fun closeDatabases() = opened.forEach { it.close() }

    protected fun money(minor: Long) = Money(Minor(minor), rub)

    /** Обмен до тишины: круг, в котором никто ничего не выгрузил и не применил. */
    protected suspend fun settle(vararg devices: Device) {
        repeat(30) {
            val busy = devices.map { d -> d.engine.sync().also { now += 10 } }.any { it.exported > 0 || it.applied > 0 || it.refused > 0 }
            if (!busy) return
        }
        throw AssertionError("devices never went quiet")
    }

    /** I-26: после обмена до тишины таблицы данных одинаковы, целостность соблюдена, отложенного нет. */
    protected suspend fun assertConverged(vararg devices: Device, label: String = "") {
        settle(*devices)
        TABLES.forEach { table ->
            val where = if (table == "app_setting") " WHERE substr(`key`, 1, 5) <> 'sync.'" else ""
            val dumps = devices.map { it.rows("SELECT * FROM `$table`$where").sorted() }
            dumps.drop(1).forEachIndexed { i, other ->
                assertEquals("$label $table: ${devices[0].name} / ${devices[i + 1].name}", dumps[0].joinToString("\n"), other.joinToString("\n"))
            }
        }
        devices.forEach { d ->
            assertEquals(label, emptyList<Any>(), BackupRepository.validate(BackupRepository(d.db).buildPayload()))
            assertTrue("$label ${d.name}: отложено ${d.db.syncDao().deferred()}", d.db.syncDao().deferred().isEmpty())
        }
    }

    private companion object {
        val TABLES = listOf(
            "currency", "account", "category", "txn", "budget", "recurrence", "import_batch", "import_alias", "category_redirect", "app_setting",
        )
    }
}
