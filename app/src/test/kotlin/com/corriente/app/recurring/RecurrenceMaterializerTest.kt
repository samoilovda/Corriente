package com.corriente.app.recurring

import com.corriente.app.ui.accounts.FakeAccountDao
import com.corriente.app.ui.recurring.FakeRecurrenceDao
import com.corriente.app.ui.txnentry.FakeTxnDao
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.model.Txn
import com.corriente.data.recurrence.RecurrenceRule
import com.corriente.data.recurrence.recurrenceTxnId
import com.corriente.data.repository.RecurrenceRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class RecurrenceMaterializerTest {

    @Test
    fun `догоняющий запуск сохраняет ранее изменённый доход и создаёт текущий`() = runTest {
        val usd = CurrencyCode("USD")
        val accountDao = FakeAccountDao()
        accountDao.insert(AccountEntity("card", "Карта", "USD", AccountKind.CARD, 0, 0))
        val txnDao = FakeTxnDao()
        val txns = TxnRepository(txnDao, accountDao)
        val recurrences = RecurrenceRepository(FakeRecurrenceDao(), txnDao)
        val january = LocalDate.of(2026, 1, 31)
        val february = LocalDate.of(2026, 2, 28)
        val amount = Money(Minor(12_345), usd)
        val rule = recurrences.create(
            kind = TxnKind.INCOME, accountId = "card", categoryId = null, amount = amount,
            note = "Зарплата", rule = RecurrenceRule.DayOfMonth(31), startsOn = january,
        )
        val existing = txns.addIncome(
            "card", Money(Minor(13_000), usd), null, january, "Уточнённая сумма",
            id = recurrenceTxnId(rule.id, january),
        )

        assertEquals(0, RecurrenceMaterializer.materializeDue(february, recurrences, txns, "[авто]"))
        val februaryId = recurrenceTxnId(rule.id, february)
        val rows = txns.observeAll().first().associateBy { it.date }
        assertEquals(setOf(january, february), rows.keys)
        assertEquals(existing, rows.getValue(january))
        val created = rows.getValue(february) as Txn.Income
        assertEquals(februaryId, created.id)
        assertEquals(amount, created.amount)
        assertEquals("[авто] — Зарплата", created.note)
        val updated = requireNotNull(recurrences.getById(rule.id))
        assertEquals(LocalDate.of(2026, 3, 31), updated.nextRunOn)
        assertEquals(februaryId, updated.lastCreatedTxnId)

        assertEquals(0, RecurrenceMaterializer.materializeDue(february, recurrences, txns, "[авто]"))
        assertEquals(2, txns.observeAll().first().size)
    }

    // Ревизия 22.12, №5: дата правила пришла с чужой правкой прежней, а операцию этой даты уже удалили.
    @Test
    fun `удалённая операция не создаётся заново, дата правила сдвигается`() = runTest {
        val usd = CurrencyCode("USD")
        val accountDao = FakeAccountDao()
        accountDao.insert(AccountEntity("card", "Карта", "USD", AccountKind.CARD, 0, 0))
        val txnDao = FakeTxnDao()
        val txns = TxnRepository(txnDao, accountDao)
        val recurrences = RecurrenceRepository(FakeRecurrenceDao(), txnDao)
        val january = LocalDate.of(2026, 1, 31)
        val rule = recurrences.create(
            kind = TxnKind.EXPENSE, accountId = "card", categoryId = null, amount = Money(Minor(100), usd),
            note = null, rule = RecurrenceRule.DayOfMonth(31), startsOn = january,
        )
        val deleted = recurrenceTxnId(rule.id, january)
        assertEquals(0, RecurrenceMaterializer.materializeDue(january, recurrences, txns, "[авто]", wasDeleted = { it == deleted }))
        assertEquals(emptyList<Txn>(), txns.observeAll().first())
        assertEquals(LocalDate.of(2026, 2, 28), recurrences.getById(rule.id)?.nextRunOn)
    }
}
