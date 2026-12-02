package com.corriente.data.desktop

import com.corriente.data.backup.BackupRepository
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.model.Txn
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.BudgetRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.sync.FileSyncFolder
import com.corriente.data.sync.Hlc
import com.corriente.data.sync.SyncEngine
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

/**
 * Десктоп (D2): тот же слой данных на JVM со встроенным SQLite — засев, триггеры, синхронизация «телефон ↔ ноутбук»
 * через общую папку, проверка целостности. Тест идёт без эмулятора.
 */
class DesktopSyncTest {

    @get:Rule val tmp = TemporaryFolder()
    private val rub = CurrencyCode("RUB")

    @Test
    fun seededDatabaseLooksLikeTheAndroidOne() = runBlocking {
        val db = DesktopDatabase.open(tmp.newFile("a.db").also { it.delete() })
        val categories = db.categoryDao().observeAll().first()
        assertTrue(categories.any { it.id == "seed-exp-groceries" })
        assertTrue(db.currencyDao().observeAll().first().any { it.code == "RUB" && it.isActive })
        db.close()
    }

    @Test
    fun phoneAndLaptopSyncThroughAFolder() = runBlocking {
        val folder = FileSyncFolder(tmp.newFolder("sync"))
        val phone = DesktopDatabase.open(tmp.newFile("phone.db").also { it.delete() })
        val laptop = DesktopDatabase.open(tmp.newFile("laptop.db").also { it.delete() })
        val phoneEngine = SyncEngine(phone, folder)
        val laptopEngine = SyncEngine(laptop, folder)

        val cash = AccountRepository(phone.accountDao()).create("Нал", rub, AccountKind.CASH, Money(Minor(100_00), rub), 0)
        TxnRepository(phone.txnDao(), phone.accountDao()).addExpense(cash.id, Money(Minor(5_00), rub), "seed-exp-groceries", LocalDate.of(2026, 10, 11))
        phoneEngine.enable("phone", primary = true, baseline = true)
        phoneEngine.sync()

        laptopEngine.enable("laptop", primary = false, baseline = false)
        laptopEngine.sync()
        val laptopTxns = TxnRepository(laptop.txnDao(), laptop.accountDao())
        assertEquals(1, laptopTxns.observeAll().first().size)

        // ввод на ноутбуке доходит до телефона
        val t = laptopTxns.addIncome(cash.id, Money(Minor(50_00), rub), null, LocalDate.of(2026, 10, 11), "с ноутбука")
        laptopEngine.sync()
        phoneEngine.sync()
        val onPhone = TxnRepository(phone.txnDao(), phone.accountDao()).getById(t.id) as Txn.Income
        assertEquals("с ноутбука", onPhone.note)

        listOf(phone, laptop).forEach { db ->
            assertTrue(BackupRepository.validate(BackupRepository(db).buildPayload()).isEmpty())
            db.close()
        }
    }

    // T3: бюджет одной категории и валюты, созданный на обоих устройствах, после обмена — один (меньший id).
    @Test
    fun sameBudgetOnBothDevicesBecomesOne() = runBlocking {
        val folder = FileSyncFolder(tmp.newFolder("sync-budget"))
        val phone = DesktopDatabase.open(tmp.newFile("phone-b.db").also { it.delete() })
        val laptop = DesktopDatabase.open(tmp.newFile("laptop-b.db").also { it.delete() })
        val phoneEngine = SyncEngine(phone, folder)
        val laptopEngine = SyncEngine(laptop, folder)
        phoneEngine.enable("phone", primary = true, baseline = true)
        phoneEngine.sync()
        laptopEngine.enable("laptop", primary = false, baseline = false)
        laptopEngine.sync()

        val a = BudgetRepository(phone.budgetDao()).create("seed-exp-groceries", Money(Minor(10_000), rub), LocalDate.of(2026, 10, 1))
        val b = BudgetRepository(laptop.budgetDao()).create("seed-exp-groceries", Money(Minor(20_000), rub), LocalDate.of(2026, 10, 1))
        repeat(4) { phoneEngine.sync(); laptopEngine.sync() }

        val winner = minOf(a.id, b.id)
        assertEquals(listOf(winner), BudgetRepository(phone.budgetDao()).observeAll().first().map { it.id })
        assertEquals(listOf(winner), BudgetRepository(laptop.budgetDao()).observeAll().first().map { it.id })
        listOf(phone, laptop).forEach { db ->
            assertTrue(BackupRepository.validate(BackupRepository(db).buildPayload()).isEmpty())
            db.close()
        }
    }

    @Test
    fun `при равных часах id устройства выбирает весь перевод, более позднее удаление выигрывает`() = runBlocking {
        val folder = FileSyncFolder(tmp.newFolder("sync-transfer"))
        val phone = DesktopDatabase.inMemory()
        val laptop = DesktopDatabase.inMemory()
        try {
            var phoneTime = 1_780_000_000_000L
            var laptopTime = phoneTime
            val phoneEngine = SyncEngine(phone, folder) { phoneTime }
            val laptopEngine = SyncEngine(laptop, folder) { laptopTime }
            val phoneTxns = TxnRepository(phone.txnDao(), phone.accountDao())
            val laptopTxns = TxnRepository(laptop.txnDao(), laptop.accountDao())
            val usd = CurrencyCode("USD")
            val accounts = AccountRepository(phone.accountDao())
            val cash = accounts.create("Наличные", rub, AccountKind.CASH, Money.zero(rub), 0)
            val card = accounts.create("Карта", usd, AccountKind.CARD, Money.zero(usd), 0)
            val day = LocalDate.of(2026, 10, 11)
            val id = phoneTxns.addTransfer(cash.id, Money(Minor(8_000), rub), card.id, Money(Minor(100), usd), day).id
            phoneEngine.enable("phone", primary = true, baseline = true)
            phoneEngine.sync()
            laptopEngine.enable("laptop", primary = false, baseline = false)
            laptopEngine.sync()

            phoneTime += 1_000
            laptopTime = phoneTime
            val phoneEdit = phoneTxns.updateTransfer(
                id, cash.id, Money(Minor(16_000), rub), card.id, Money(Minor(200), usd), day, "Телефон",
            )
            val laptopEdit = laptopTxns.updateTransfer(
                id, cash.id, Money(Minor(24_000), rub), card.id, Money(Minor(300), usd), day, "Ноутбук",
            )
            val phoneId = requireNotNull(phoneEngine.deviceId())
            val laptopId = requireNotNull(laptopEngine.deviceId())
            val winner = if (phoneId > laptopId) phoneEdit else laptopEdit
            val winningVersion = Hlc(phoneTime, 0, maxOf(phoneId, laptopId)).encode()

            phoneEngine.sync()
            laptopEngine.sync()
            phoneEngine.sync()
            assertEquals(winner, phoneTxns.getById(id))
            assertEquals(winner, laptopTxns.getById(id))
            assertEquals(winningVersion, phone.syncDao().meta("txn", id)?.hlc)
            assertEquals(winningVersion, laptop.syncDao().meta("txn", id)?.hlc)

            phoneTime += 1_000
            laptopTime = phoneTime + 1_000
            phoneTxns.updateTransfer(
                id, cash.id, Money(Minor(32_000), rub), card.id, Money(Minor(400), usd), day, "Устаревшая правка",
            )
            laptopTxns.deleteById(id)
            laptopEngine.sync()
            phoneEngine.sync()
            laptopEngine.sync()

            assertNull(phoneTxns.getById(id))
            assertNull(laptopTxns.getById(id))
            val tombstone = requireNotNull(laptop.syncDao().meta("txn", id))
            assertTrue(tombstone.deleted)
            assertEquals(Hlc(laptopTime, 0, laptopId).encode(), tombstone.hlc)
            assertEquals(tombstone, phone.syncDao().meta("txn", id))
        } finally {
            laptop.close()
            phone.close()
        }
    }
}
