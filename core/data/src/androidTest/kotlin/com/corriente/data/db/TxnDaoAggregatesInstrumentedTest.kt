package com.corriente.data.db

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CurrencyEntity
import com.corriente.data.db.entity.TxnEntity
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.model.toDomain
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.usecase.AccountBalanceUseCase
import com.corriente.data.usecase.accountBalance
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/** F2.1 — SQL-агрегаты `observeAccountDeltas` / `observeRange` совпадают с чистыми функциями. */
class TxnDaoAggregatesInstrumentedTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        runBlocking {
            db.currencyDao().insertAll(
                listOf(
                    CurrencyEntity("RUB", 2, 2, "₽", isActive = true),
                    CurrencyEntity("USD", 2, 2, "$", isActive = true),
                ),
            )
            db.accountDao().insert(AccountEntity("cash", "Наличные", "RUB", AccountKind.CASH, 10_000_00, 0))
            db.accountDao().insert(AccountEntity("card", "Карта", "USD", AccountKind.CARD, 0, 0))
        }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun deltasMatchThePureBalanceFunction() = runBlocking {
        val txns = listOf(
            TxnEntity("i", TxnKind.INCOME, "2026-01-01", 0, 0, "cash", 5_000_00, "RUB"),
            TxnEntity("e", TxnKind.EXPENSE, "2026-02-01", 0, 0, "cash", 1_250_00, "RUB"),
            TxnEntity(
                "t", TxnKind.TRANSFER, "2026-03-01", 0, 0, "cash", 8_695_00, "RUB",
                toAccountId = "card", toAmountMinor = 100_00, toCurrencyCode = "USD",
            ),
        )
        db.txnDao().insertAll(txns)

        val deltas = db.txnDao().observeAccountDeltas().first().associate { it.accountId to it.deltaMinor }
        val accounts = (db.accountDao().observeActive().first()).associateBy { it.id }
        val domain = txns.map { it.toDomain() }

        listOf("cash", "card").forEach { id ->
            val acc = accounts.getValue(id).toDomain()
            val fromSql = Money(Minor(acc.openingBalance.amount.raw + (deltas[id] ?: 0L)), acc.currency)
            assertEquals(accountBalance(acc, domain), fromSql)
        }

        // observeRange отсекает по дате
        assertEquals(1, db.txnDao().observeRange("2026-02-01", "2026-02-28").first().size)
        assertEquals(true, db.txnDao().observeAnyExist().first())
    }

    @Test
    fun datedAndFullBalancesMatchThePureFunctionIncludingFutureTransfersAndAdjustments() = runBlocking {
        val day = LocalDate.of(2026, 2, 28)
        val next = day.plusDays(1).toString()
        val entities = listOf(
            TxnEntity("i", TxnKind.INCOME, "2026-01-01", 0, 0, "cash", 500_00, "RUB"),
            TxnEntity("e", TxnKind.EXPENSE, day.toString(), 0, 0, "cash", 120_00, "RUB"),
            TxnEntity(
                "t", TxnKind.TRANSFER, next, 0, 0, "cash", 980_00, "RUB",
                toAccountId = "card", toAmountMinor = 10_00, toCurrencyCode = "USD",
            ),
            TxnEntity("a", TxnKind.ADJUSTMENT, next, 0, 0, "card", -5_00, "USD"),
            TxnEntity("i2", TxnKind.INCOME, next, 0, 0, "cash", 100_00, "RUB"),
        )
        db.txnDao().insertAll(entities)
        val txns = entities.map { it.toDomain() }
        val balances = AccountBalanceUseCase(AccountRepository(db.accountDao()), TxnRepository(db.txnDao(), db.accountDao()))
        val current = balances.observeBalancesThrough(day).first()
        assertEquals(setOf("cash", "card"), current.map { it.account.id }.toSet())
        current.forEach { row ->
            assertEquals(accountBalance(row.account, txns.filter { it.date <= day }), row.balance)
            assertEquals(accountBalance(row.account, txns), row.fullBalance)
        }
        val tomorrow = balances.observeBalancesThrough(day.plusDays(1)).first()
        assertEquals(current.map { it.fullBalance }, tomorrow.map { it.balance })
    }

    // A1.1
    @Test
    fun observeAnyBeforeIsStrict() = runBlocking {
        db.txnDao().insert(TxnEntity("e", TxnKind.EXPENSE, "2026-02-01", 0, 0, "cash", 100, "RUB"))
        assertEquals(true, db.txnDao().observeAnyBefore("2026-02-02").first())
        assertEquals(false, db.txnDao().observeAnyBefore("2026-02-01").first())
    }

    // A2.11: остаток «до» и операции счёта за диапазон совпадают с чистой balanceSeries; межвалютные переводы — отдельным запросом.
    @Test
    fun accountRangeQueriesMatchThePureBalanceSeries() = runBlocking {
        val txns = listOf(
            TxnEntity("i", TxnKind.INCOME, "2026-01-01", 0, 0, "cash", 5_000_00, "RUB"),
            TxnEntity("e", TxnKind.EXPENSE, "2026-02-01", 0, 0, "cash", 1_250_00, "RUB"),
            TxnEntity(
                "t", TxnKind.TRANSFER, "2026-02-10", 0, 0, "cash", 8_695_00, "RUB",
                toAccountId = "card", toAmountMinor = 100_00, toCurrencyCode = "USD",
            ),
            TxnEntity("e2", TxnKind.EXPENSE, "2026-03-05", 0, 0, "cash", 100_00, "RUB"),
        )
        db.txnDao().insertAll(txns)
        val account = db.accountDao().getById("cash")!!.toDomain()
        val range = java.time.LocalDate.of(2026, 2, 5)..java.time.LocalDate.of(2026, 3, 10)

        val delta = db.txnDao().observeAccountDeltaBefore("cash", range.start.toString()).first()
        val inRange = db.txnDao().observeForAccountInRange("cash", range.start.toString(), range.endInclusive.toString())
            .first().map { it.toDomain() }
        val fromSql = com.corriente.data.usecase.balanceSeriesFrom(
            Money(Minor(account.openingBalance.amount.raw + delta), account.currency), account, inRange, range,
        )

        assertEquals(com.corriente.data.usecase.balanceSeries(account, txns.map { it.toDomain() }, range), fromSql)
        assertEquals(listOf("t"), db.txnDao().observeCrossCurrencyTransfers().first().map { it.id })
        // приёмник перевода тоже видит его в своём диапазоне и в остатке «до»
        assertEquals(100_00L, db.txnDao().observeAccountDeltaBefore("card", "2026-03-01").first())
    }
}
