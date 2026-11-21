package com.corriente.data.usecase

import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.model.Account
import com.corriente.data.model.Txn
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.FakeAccountDao
import com.corriente.data.repository.FakeTxnDao
import com.corriente.data.repository.TxnRepository
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/**
 * Логика этого файла заранее прогнана вне Android/Room в throwaway JVM-гарнитуре (см. итоговое
 * сообщение сессии) — 5/5 зелёных на тех же сценариях. Здесь — тот же тест на реальных
 * доменных типах модуля, для прогона в Android Studio (README "Известное ограничение окружения").
 */
class AccountBalanceUseCaseTest {

    private val rub = CurrencyCode("RUB")
    private val usd = CurrencyCode("USD")

    private fun account(id: String, currency: CurrencyCode, opening: Long, includeInTotal: Boolean = true) = Account(
        id = id, name = id, currency = currency, kind = AccountKind.CASH,
        openingBalance = Money(Minor(opening), currency), color = 0, icon = null,
        displayOrder = 0, isArchived = false, includeInTotal = includeInTotal,
    )

    @Test
    fun `balance is opening plus income minus expense, transfers excluded from other accounts`() {
        val cash = account("cash", rub, opening = 10_000_00)
        val other = account("other", rub, opening = 0)
        val txns = listOf(
            Txn.Income("i1", LocalDate.of(2026, 1, 1), 0, 0, "cash", Money(Minor(5_000_00), rub), null),
            Txn.Expense("e1", LocalDate.of(2026, 1, 2), 0, 0, "cash", Money(Minor(1_250_75), rub), null),
            Txn.Expense("e2", LocalDate.of(2026, 1, 3), 0, 0, "other", Money(Minor(999_00), rub), null),
        )
        assertEquals(Money(Minor(13_749_25), rub), accountBalance(cash, txns))
    }

    @Test
    fun `cross-currency transfer debits one account and credits the other in its own currency`() {
        // Пара строк из testdata/monefy_sample.csv (05/03/2021): Cash -8695 RUB -> Card $ +100.001 USD.
        // Здесь - парсящаяся сумма (2 знака): "100.001" при minorUnits=2 отвергается самим
        // MonefyAmountParser (docs/MONEFY_IMPORT.md §4), до Txn такая строка не доходит вовсе.
        val cashRub = account("cash", rub, opening = 100_000_00)
        val cardUsd = account("card_usd", usd, opening = 0)
        val transfer = Txn.Transfer(
            id = "t1", date = LocalDate.of(2021, 3, 5), createdAt = 0, updatedAt = 0,
            fromAccountId = "cash", fromAmount = Money(Minor(8_695_00), rub),
            toAccountId = "card_usd", toAmount = Money(Minor(100_00), usd),
        )
        assertEquals(Money(Minor(91_305_00), rub), accountBalance(cashRub, listOf(transfer)))
        assertEquals(Money(Minor(100_00), usd), accountBalance(cardUsd, listOf(transfer)))
    }

    @Test
    fun `transfer never leaks into a third, unrelated account`() {
        val bystander = account("bystander", rub, opening = 500_00)
        val transfer = Txn.Transfer(
            "t1", LocalDate.of(2026, 1, 1), 0, 0,
            "cash", Money(Minor(100_00), rub), "savings", Money(Minor(100_00), rub),
        )
        assertEquals(Money(Minor(500_00), rub), accountBalance(bystander, listOf(transfer)))
    }

    @Test
    fun `totalsByCurrency groups by currency and skips accounts excluded from the total`() {
        val cash = AccountBalance(account("cash", rub, 0), Money(Minor(10_000_00), rub))
        val savings = AccountBalance(account("savings", rub, 0), Money(Minor(5_000_00), rub))
        val cardUsd = AccountBalance(account("card_usd", usd, 0), Money(Minor(900_00), usd))
        val hiddenDebt = AccountBalance(
            account("debt", rub, 0, includeInTotal = false),
            Money(Minor(-50_000_00), rub),
        )

        val totals = totalsByCurrency(listOf(cash, savings, cardUsd, hiddenDebt))

        assertEquals(Money(Minor(15_000_00), rub), totals.getValue(rub))
        assertEquals(Money(Minor(900_00), usd), totals.getValue(usd))
        assertEquals(2, totals.size)
    }

    @Test
    fun `totalsByCurrency never mixes different currencies into one number - ADR-012`() {
        val cash = AccountBalance(account("cash", rub, 0), Money(Minor(1), rub))
        val cardUsd = AccountBalance(account("card_usd", usd, 0), Money(Minor(1), usd))
        val totals = totalsByCurrency(listOf(cash, cardUsd))
        assertEquals(setOf(rub, usd), totals.keys)
    }

    @Test
    fun `adjustment changes only its own account balance, by its signed amount`() {
        val cash = account("cash", rub, opening = 10_000_00)
        val other = account("other", rub, opening = 500_00)
        val txns = listOf(
            Txn.Adjustment("a1", LocalDate.of(2026, 1, 1), 0, 0, "cash", Money(Minor(-2_891_00), rub)),
            Txn.Adjustment("a2", LocalDate.of(2026, 1, 2), 0, 0, "cash", Money(Minor(100_00), rub)),
        )
        assertEquals(Money(Minor(7_209_00), rub), accountBalance(cash, txns))
        assertEquals(Money(Minor(500_00), rub), accountBalance(other, txns))
    }

    @Test
    fun `dated balances include both sides of transfers and keep full balances available`() = runBlocking {
        val accountDao = FakeAccountDao()
        accountDao.insert(AccountEntity("cash", "Наличные", "RUB", AccountKind.CASH, 10_000_00, 0))
        accountDao.insert(AccountEntity("card", "Карта", "USD", AccountKind.CARD, 100_00, 0))
        accountDao.insert(AccountEntity("debt", "Долг", "RUB", AccountKind.DEBT, -100_00, 0, includeInTotal = false))
        accountDao.insert(AccountEntity("old", "Архив", "RUB", AccountKind.CASH, 200_00, 0, isArchived = true))
        val txns = TxnRepository(FakeTxnDao(), accountDao)
        val balances = AccountBalanceUseCase(AccountRepository(accountDao), txns)
        val today = LocalDate.of(2026, 1, 31)
        val tomorrow = today.plusDays(1)
        txns.addExpense("cash", Money(Minor(200_00), rub), null, today)
        txns.addTransfer("cash", Money(Minor(1_000_00), rub), "card", Money(Minor(20_00), usd), tomorrow)
        txns.addIncome("cash", Money(Minor(250_00), rub), null, tomorrow)
        txns.addAdjustment("cash", Money(Minor(-50_00), rub), tomorrow)
        txns.addIncome("debt", Money(Minor(20_00), rub), null, tomorrow)
        txns.addExpense("debt", Money(Minor(20_00), rub), null, tomorrow)

        val current = balances.observeBalancesThrough(today).first()
        val rows = current.associateBy { it.account.id }
        assertEquals(setOf("cash", "card", "debt"), rows.keys)
        assertEquals(Money(Minor(9_800_00), rub), rows.getValue("cash").balance)
        assertEquals(Money(Minor(9_000_00), rub), rows.getValue("cash").fullBalance)
        assertEquals(Money(Minor(100_00), usd), rows.getValue("card").balance)
        assertEquals(Money(Minor(120_00), usd), rows.getValue("card").fullBalance)
        assertEquals(Money(Minor(-100_00), rub), rows.getValue("debt").fullBalance)
        assertEquals(rows.getValue("debt").balance, rows.getValue("debt").fullBalance)
        assertEquals(mapOf(rub to Money(Minor(9_800_00), rub), usd to Money(Minor(100_00), usd)), totalsByCurrency(current))
        assertEquals(current.map { it.fullBalance }, balances.observeBalances().first().map { it.balance })
        assertEquals(current.map { it.fullBalance }, balances.observeBalancesThrough(tomorrow).first().map { it.balance })
    }

}
