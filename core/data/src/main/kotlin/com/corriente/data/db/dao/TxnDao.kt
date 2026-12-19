package com.corriente.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.corriente.data.db.entity.TxnEntity
import kotlinx.coroutines.flow.Flow


@Dao
abstract class TxnDao {
    @Insert
    abstract suspend fun insert(txn: TxnEntity)

    @Transaction
    internal open suspend fun insertValidated(txn: TxnEntity, validate: suspend () -> Unit) {
        validate()
        insert(txn)
    }

    @Insert
    abstract suspend fun insertAll(txns: List<TxnEntity>)

    @Update
    abstract suspend fun update(txn: TxnEntity)

    /** Проверка снимка, проверка связанных данных и UPDATE выполняются в одной транзакции Room. */
    @Transaction
    open suspend fun updateIfUnchanged(
        expected: TxnEntity,
        replacement: TxnEntity,
        validate: suspend () -> Unit,
    ): Boolean {
        require(expected.id == replacement.id)
        if (getById(expected.id) != expected) return false
        validate()
        update(replacement)
        return true
    }

    @Delete
    abstract suspend fun delete(txn: TxnEntity)

    @Query("SELECT * FROM txn WHERE account_id = :accountId OR to_account_id = :accountId ORDER BY date DESC, created_at DESC")
    abstract fun observeForAccount(accountId: String): Flow<List<TxnEntity>>

    /** A2.11: операции счёта (источник или приёмник) за диапазон [from]..[to] включительно — «Динамика по счёту». */
    @Query(
        """
        SELECT * FROM txn
        WHERE (account_id = :accountId OR to_account_id = :accountId) AND date >= :from AND date <= :to
        ORDER BY date DESC, created_at DESC
        """,
    )
    abstract fun observeForAccountInRange(accountId: String, from: String, to: String): Flow<List<TxnEntity>>

    /**
     * A2.11: сумма движений счёта [accountId] за все дни строго до [before] (в валюте счёта) — начальный остаток
     * периода для графика считается в SQL, а не сканом всей таблицы в памяти.
     */
    @Query(
        """
        SELECT COALESCE(SUM(delta), 0) FROM (
            SELECT CASE kind WHEN 'INCOME' THEN amount_minor WHEN 'ADJUSTMENT' THEN amount_minor ELSE -amount_minor END AS delta
            FROM txn WHERE account_id = :accountId AND date < :before
            UNION ALL
            SELECT to_amount_minor AS delta
            FROM txn WHERE kind = 'TRANSFER' AND to_account_id = :accountId AND date < :before
        )
        """,
    )
    abstract fun observeAccountDeltaBefore(accountId: String, before: String): Flow<Long>

    /** A2.11: только межвалютные переводы — вход отчёта «мои курсы обмена» (`fxDeals` другого и не смотрит). */
    @Query("SELECT * FROM txn WHERE kind = 'TRANSFER' AND currency_code != to_currency_code ORDER BY date DESC, created_at DESC")
    abstract fun observeCrossCurrencyTransfers(): Flow<List<TxnEntity>>

    /** Корректировки баланса — поиск по слову «корректировка» (у них нет ни заметки, ни категории). */
    @Query("SELECT * FROM txn WHERE kind = 'ADJUSTMENT' ORDER BY date DESC, created_at DESC")
    abstract fun observeAdjustments(): Flow<List<TxnEntity>>

    @Query("SELECT * FROM txn ORDER BY date DESC, created_at DESC")
    abstract fun observeAll(): Flow<List<TxnEntity>>

    /** Операции за период (F2.1) — список/отчёт подписываются на диапазон, а не на всю таблицу. */
    @Query(
        "SELECT * FROM txn WHERE date >= :from AND date <= :to ORDER BY date DESC, created_at DESC",
    )
    abstract fun observeRange(from: String, to: String): Flow<List<TxnEntity>>

    /**
     * Сумма движений по каждому счёту в его валюте (F2.1). Расход/перевод-источник — со знаком
     * минус, доход/перевод-приёмник — плюс; всё в самом SQL. Знак валюты счёта единствен (I-15),
     * поэтому `GROUP BY account_id, currency_code` даёт одну строку на счёт.
     */
    @Query(
        "SELECT account_id AS accountId, currency_code AS currencyCode, SUM(delta) AS deltaMinor " +
            ACCOUNT_MOVEMENTS + " GROUP BY account_id, currency_code",
    )
    abstract fun observeAccountDeltas(): Flow<List<AccountDeltaRow>>

    /** Остаток на дату и с учётом будущих записей строятся из одного снимка движений. */
    @Query(
        "SELECT account_id AS accountId, SUM(delta) AS deltaMinor, " +
            "SUM(CASE WHEN date <= :through THEN delta ELSE 0 END) AS throughMinor " +
            ACCOUNT_MOVEMENTS + " GROUP BY account_id, currency_code",
    )
    abstract fun observeAccountDeltasThrough(through: String): Flow<List<AccountDeltaThroughRow>>

    @Query(
        "SELECT COALESCE(SUM(delta), 0) " + ACCOUNT_MOVEMENTS +
            " WHERE account_id = :accountId AND currency_code = :currencyCode AND date <= :through",
    )
    protected abstract suspend fun getAccountDeltaThrough(accountId: String, currencyCode: String, through: String): Long

    /** Чтение движений, проверка остатка и запись корректировки идут в одной транзакции. */
    @Transaction
    open suspend fun applyBalanceAdjustment(
        accountId: String,
        currencyCode: String,
        through: String,
        apply: suspend (Long) -> Boolean,
    ): Boolean = apply(getAccountDeltaThrough(accountId, currencyCode, through))

    @Query("SELECT * FROM txn WHERE id = :id")
    abstract suspend fun getById(id: String): TxnEntity?

    /** Есть ли в БД хоть одна операция — чтобы отличать «окно пусто» от «операций нет вовсе» (F2.1/F2.5). */
    @Query("SELECT EXISTS(SELECT 1 FROM txn)")
    abstract fun observeAnyExist(): Flow<Boolean>

    /** A1.1: есть ли операции строго раньше [before] — чтобы «Показать ещё» появлялась, только когда есть что показать. */
    @Query("SELECT EXISTS(SELECT 1 FROM txn WHERE date < :before)")
    abstract fun observeAnyBefore(before: String): Flow<Boolean>

    /** Счета самых недавно внесённых операций (по времени записи, не по дате) — какой счёт открыть при запуске. */
    @Query("SELECT account_id FROM txn ORDER BY created_at DESC LIMIT :limit")
    abstract suspend fun recentAccountIds(limit: Int): List<String>

    /** Счета по убыванию числа операций с даты [since] (ISO) — «самый частый счёт»; при равенстве — тот, где операция новее. */
    @Query(
        """
        SELECT account_id FROM txn WHERE date >= :since
        GROUP BY account_id ORDER BY COUNT(*) DESC, MAX(created_at) DESC LIMIT :limit
        """,
    )
    abstract suspend fun frequentAccountIds(since: String, limit: Int): List<String>

    /** Общее число операций (R1.5) — плашка напоминания о бэкапе не грузит весь список ради счётчика. */
    @Query("SELECT COUNT(*) FROM txn")
    abstract fun observeCount(): Flow<Int>

    @Query("DELETE FROM txn")
    abstract suspend fun deleteAll()

    /**
     * R2.1: полнотекстовый поиск по заметке (через `txn_fts` MATCH) плюс операции счетов [accountIds] и категорий
     * [categoryIds] — их подбирает по названию вызывающий ([com.corriente.data.repository.TxnRepository.search], W11:
     * регистр кириллицы SQLite без ICU не сворачивает). [ftsQuery] — уже подготовленный MATCH-запрос
     * ([com.corriente.data.db.buildFtsPrefixQuery]). Не участвует в окне `observeRange` намеренно: поиск ищет по всей
     * истории, а не только по подгруженным месяцам (критерий приёмки R2.1).
     */
    @Query(
        """
        SELECT * FROM txn
        WHERE (:ftsQuery != '' AND rowid IN (SELECT docid FROM txn_fts WHERE txn_fts MATCH :ftsQuery))
           OR account_id IN (:accountIds)
           OR to_account_id IN (:accountIds)
           OR category_id IN (:categoryIds)
        ORDER BY date DESC, created_at DESC
        """,
    )
    abstract fun search(ftsQuery: String, accountIds: List<String>, categoryIds: List<String>): Flow<List<TxnEntity>>
}

private const val ACCOUNT_MOVEMENTS = """
    FROM (
        SELECT account_id, currency_code, date,
            CASE kind
                WHEN 'INCOME' THEN amount_minor
                WHEN 'ADJUSTMENT' THEN amount_minor
                WHEN 'EXPENSE' THEN -amount_minor
                WHEN 'TRANSFER' THEN -amount_minor
            END AS delta
        FROM txn
        UNION ALL
        SELECT to_account_id AS account_id, to_currency_code AS currency_code, date, to_amount_minor AS delta
        FROM txn WHERE kind = 'TRANSFER'
    )
"""
