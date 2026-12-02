package com.corriente.app.ui.txnentry

import com.corriente.data.db.dao.AccountDeltaRow
import com.corriente.data.db.dao.AccountDeltaThroughRow
import com.corriente.data.db.dao.TxnDao
import com.corriente.data.db.entity.TxnEntity
import com.corriente.data.db.entity.TxnKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** In-memory [TxnDao] для теста ViewModel ввода операции. */
class FakeTxnDao : TxnDao() {

    val rows = MutableStateFlow<List<TxnEntity>>(emptyList())

    /** Установить, чтобы записи бросали — для тестов обработки ошибок записи (F0.2). */
    var failWith: Throwable? = null
    var beforeUpdate: suspend () -> Unit = {}

    override suspend fun insert(txn: TxnEntity) {
        failWith?.let { throw it }
        rows.value = rows.value + txn
    }

    override suspend fun insertAll(txns: List<TxnEntity>) {
        rows.value = rows.value + txns
    }

    override suspend fun update(txn: TxnEntity) {
        beforeUpdate()
        failWith?.let { throw it }
        rows.value = rows.value.map { if (it.id == txn.id) txn else it }
    }

    override suspend fun delete(txn: TxnEntity) {
        failWith?.let { throw it }
        rows.value = rows.value.filterNot { it.id == txn.id }
    }

    override fun observeForAccount(accountId: String): Flow<List<TxnEntity>> =
        rows.map { list -> list.filter { it.accountId == accountId || it.toAccountId == accountId } }

    /** A2.11: сколько раз кто-то подписался на всю таблицу — экраны, кроме бэкапа, не должны. */
    var observeAllCalls = 0

    override fun observeAll(): Flow<List<TxnEntity>> {
        observeAllCalls++
        return rows
    }

    override fun observeRange(from: String, to: String): Flow<List<TxnEntity>> =
        rows.map { list -> list.filter { it.date >= from && it.date <= to } }

    override fun observeForAccountInRange(accountId: String, from: String, to: String): Flow<List<TxnEntity>> =
        rows.map { list -> list.filter { (it.accountId == accountId || it.toAccountId == accountId) && it.date >= from && it.date <= to } }

    override fun observeAccountDeltaBefore(accountId: String, before: String): Flow<Long> = rows.map { list ->
        var sum = 0L
        list.filter { it.date < before }.forEach { t ->
            if (t.accountId == accountId) sum += if (t.kind == TxnKind.INCOME) t.amountMinor else -t.amountMinor
            if (t.kind == TxnKind.TRANSFER && t.toAccountId == accountId) sum += t.toAmountMinor!!
        }
        sum
    }

    override fun observeCrossCurrencyTransfers(): Flow<List<TxnEntity>> =
        rows.map { list -> list.filter { it.kind == TxnKind.TRANSFER && it.currencyCode != it.toCurrencyCode } }

    override fun observeAnyBefore(before: String): Flow<Boolean> = rows.map { list -> list.any { it.date < before } }

    override fun observeAnyExist(): Flow<Boolean> = rows.map { it.isNotEmpty() }

    override fun observeCount(): Flow<Int> = rows.map { it.size }

    override suspend fun frequentAccountIds(since: String, limit: Int): List<String> =
        rows.value.filter { it.date >= since }.groupBy { it.accountId }.entries
            .sortedWith(compareByDescending<Map.Entry<String, List<TxnEntity>>> { it.value.size }.thenByDescending { e -> e.value.maxOf { it.createdAt } })
            .take(limit).map { it.key }

    override suspend fun recentAccountIds(limit: Int): List<String> =
        rows.value.sortedByDescending { it.createdAt }.take(limit).map { it.accountId }

    override fun observeAccountDeltas(): Flow<List<AccountDeltaRow>> = rows.map(::accountDeltas)

    override fun observeAccountDeltasThrough(through: String): Flow<List<AccountDeltaThroughRow>> = rows.map { list ->
        val throughByAccount = accountDeltas(list.filter { it.date <= through }).associateBy { it.accountId }
        accountDeltas(list).map { full ->
            AccountDeltaThroughRow(full.accountId, full.deltaMinor, throughByAccount[full.accountId]?.deltaMinor ?: 0L)
        }
    }

    override suspend fun getAccountDeltaThrough(accountId: String, currencyCode: String, through: String): Long =
        accountDeltas(rows.value.filter { it.date <= through })
            .firstOrNull { it.accountId == accountId && it.currencyCode == currencyCode }?.deltaMinor ?: 0L

    private fun accountDeltas(list: List<TxnEntity>): List<AccountDeltaRow> {
        val acc = HashMap<Pair<String, String>, Long>()
        list.forEach { t ->
            val signed = when (t.kind) {
                TxnKind.INCOME, TxnKind.ADJUSTMENT -> t.amountMinor
                TxnKind.EXPENSE, TxnKind.TRANSFER -> -t.amountMinor
            }
            acc.merge(t.accountId to t.currencyCode, signed) { a, b -> a + b }
            if (t.kind == TxnKind.TRANSFER) {
                acc.merge(t.toAccountId!! to t.toCurrencyCode!!, t.toAmountMinor!!) { a, b -> a + b }
            }
        }
        return acc.map { (k, v) -> AccountDeltaRow(k.first, k.second, v) }
    }

    override suspend fun getById(id: String): TxnEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun deleteAll() {
        rows.value = emptyList()
    }

    /**
     * Упрощённая замена FTS/LIKE для юнит-теста (без Room): совпадение по заметке через
     * слова MATCH-запроса подстрокой. Поиск по названию счёта/категории проверяется отдельным
     * `[БД]`-тестом ([com.corriente.data.db.TxnDaoSearchInstrumentedTest]) на настоящем FTS4.
     */
    override fun observeAdjustments(): Flow<List<TxnEntity>> =
        rows.map { list -> list.filter { it.kind == TxnKind.ADJUSTMENT } }

    override fun search(ftsQuery: String, accountIds: List<String>, categoryIds: List<String>): Flow<List<TxnEntity>> {
        // Слова из MATCH-запроса (`"слово*"`) — подстрокой по заметке; счета и категории — по переданным id.
        val words = ftsQuery.split(' ').map { it.removePrefix("\"").removeSuffix("\"").removeSuffix("*").replace("\"\"", "\"") }
            .filter { it.isNotEmpty() }
        return rows.map { list ->
            list.filter { t ->
                (words.isNotEmpty() && words.all { w -> t.note?.lowercase()?.contains(w) == true }) ||
                    t.accountId in accountIds || t.toAccountId in accountIds || t.categoryId in categoryIds
            }
        }
    }
}
