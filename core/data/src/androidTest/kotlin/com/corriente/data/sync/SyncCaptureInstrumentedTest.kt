package com.corriente.data.sync

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.corriente.data.db.AppDatabase
import com.corriente.data.db.seedCallback
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.AppSettingEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.model.Txn
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/**
 * S1: триггеры захвата изменений на настоящем SQLite — каждая запись через репозитории попадает в `sync_outbox`,
 * а при `applying = 1`, выключенной синхронизации и для привязанных к устройству настроек — нет.
 */
class SyncCaptureInstrumentedTest {

    private lateinit var db: AppDatabase
    private val rub = CurrencyCode("RUB")

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .addCallback(AppDatabase.seedCallback())
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun outbox() = db.syncDao().outbox().map { it.tableName to it.pk }.toSet()

    private suspend fun clearOutbox() = db.syncDao().outbox().forEach { db.syncDao().removeFromOutbox(it.tableName, it.pk) }

    @Test
    fun nothingIsCapturedUntilSyncIsEnabled() = runBlocking {
        AccountRepository(db.accountDao()).create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0, null)
        assertTrue(outbox().isEmpty())
    }

    @Test
    fun repositoryWritesAreCapturedAndCoalesced() = runBlocking {
        db.syncDao().setState(SyncStateEntity(enabled = true))
        val accounts = AccountRepository(db.accountDao())
        val txns = TxnRepository(db.txnDao(), db.accountDao())
        val account = accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0, null)
        val txn = txns.addExpense(account.id, Money(Minor(100), rub), null, LocalDate.of(2026, 10, 1))
        txns.deleteById(txn.id)

        // создание + удаление одной операции — одна запись (содержимое берётся при выгрузке)
        assertEquals(setOf("account" to account.id, "txn" to txn.id), outbox())
    }

    @Test
    fun undoCategoryEditUpdatesTheSameRowAndIsCaptured() = runBlocking {
        db.syncDao().setState(SyncStateEntity(enabled = true))
        val account = AccountRepository(db.accountDao()).create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0, null)
        val category = CategoryRepository(db.categoryDao()).create("Еда", CategoryKind.EXPENSE, color = 0)
        val txns = TxnRepository(db.txnDao(), db.accountDao(), db.categoryDao())
        val original = txns.addExpense(account.id, Money(Minor(100), rub), category.id, LocalDate.of(2026, 10, 1))
        val edit = txns.updateEntryWithUndo(
            original.id, account.id, Money(Minor(200), rub), null, original.date, "новая заметка",
            TxnKind.EXPENSE,
        )
        clearOutbox()
        assertTrue(txns.undoEntryEdit(edit))
        assertEquals(setOf("txn" to original.id), outbox())
        val restored = txns.getById(original.id) as Txn.Expense
        assertEquals(original, restored.copy(updatedAt = original.updatedAt))
        assertFalse(txns.undoEntryEdit(edit))
    }

    @Test
    fun undoKeepsTheEditIfTheOriginalAccountNowHasAnotherCurrency() = runBlocking {
        val accounts = AccountRepository(db.accountDao())
        val source = accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        val target = accounts.create("Карта", rub, AccountKind.CARD, Money(Minor(0), rub), 0)
        val txns = TxnRepository(db.txnDao(), db.accountDao())
        val amount = Money(Minor(100), rub)
        val original = txns.addExpense(source.id, amount, null, LocalDate.of(2026, 10, 1))
        val edit = txns.updateEntryWithUndo(original.id, target.id, amount, null, original.date, null, TxnKind.EXPENSE)
        val saved = txns.getById(original.id)

        val usd = CurrencyCode("USD")
        accounts.setCurrencyAndOpeningBalanceBeforeFirstUse(source.id, usd, Money(Minor(0), usd))
        val result = runCatching { txns.undoEntryEdit(edit) }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals(saved, txns.getById(original.id))
    }

    @Test
    fun applyingRemoteChangesIsNotCapturedBack() = runBlocking {
        db.syncDao().setState(SyncStateEntity(enabled = true, applying = true))
        AccountRepository(db.accountDao()).create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0, null)
        assertTrue(outbox().isEmpty())
    }

    @Test
    fun deviceBoundSettingsStayLocal() = runBlocking {
        db.syncDao().setState(SyncStateEntity(enabled = true))
        db.appSettingDao().set(AppSettingEntity("app_lock.mode", "ALWAYS"))
        db.appSettingDao().set(AppSettingEntity("sync.device_id", "x"))
        db.appSettingDao().set(AppSettingEntity("auto_backup.tree_uri", "content://x"))
        db.appSettingDao().set(AppSettingEntity("overview.categories", "a,b"))
        assertEquals(setOf("app_setting" to "overview.categories"), outbox())
    }

    @Test
    fun categoryMergeCapturesEveryTouchedRow() = runBlocking {
        val accounts = AccountRepository(db.accountDao())
        val categories = CategoryRepository(db.categoryDao())
        val txns = TxnRepository(db.txnDao(), db.accountDao())
        val account = accounts.create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0, null)
        val from = categories.create("Такси", CategoryKind.EXPENSE, null, 0, null)
        val into = categories.create("Транспорт2", CategoryKind.EXPENSE, null, 0, null)
        val txn = txns.addExpense(account.id, Money(Minor(100), rub), from.id, LocalDate.of(2026, 10, 1))

        db.syncDao().setState(SyncStateEntity(enabled = true))
        clearOutbox()
        categories.mergeInto(from.id, into.id)

        val captured = outbox()
        assertTrue(captured.toString(), ("txn" to txn.id) in captured)
        assertTrue(captured.toString(), ("category" to from.id) in captured)
    }

    // Room пишет UPDATE OR ABORT — оно перекрывает правило конфликта в триггере. Две правки одной строки до выгрузки
    // не должны падать на ключе sync_outbox.
    @Test
    fun editingTheSameRowTwiceBeforeExportDoesNotFail() = runBlocking {
        db.syncDao().setState(SyncStateEntity(enabled = true))
        val account = AccountRepository(db.accountDao()).create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0, null)
        val txns = TxnRepository(db.txnDao(), db.accountDao())
        val txn = txns.addExpense(account.id, Money(Minor(100), rub), null, LocalDate.of(2026, 10, 1))
        txns.updateEntry(txn.id, account.id, Money(Minor(200), rub), null, LocalDate.of(2026, 10, 1), "1")
        txns.updateEntry(txn.id, account.id, Money(Minor(300), rub), null, LocalDate.of(2026, 10, 1), "2")
        AccountRepository(db.accountDao()).update(account.id, "Нал2", 0, null, true)
        AccountRepository(db.accountDao()).update(account.id, "Нал3", 0, null, true)
        assertEquals(setOf("account" to account.id, "txn" to txn.id), outbox())
    }
}
