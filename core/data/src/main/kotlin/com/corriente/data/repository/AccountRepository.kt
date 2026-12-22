package com.corriente.data.repository

import com.corriente.data.db.dao.AccountDao
import com.corriente.data.db.dao.writeAccount
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.model.Account
import com.corriente.data.model.toDomain
import com.corriente.data.model.toEntity
import com.corriente.money.CurrencyCode
import com.corriente.money.Money
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

/**
 * Enforced здесь, а не в Room (T0.4: у Room 2.8 нет проверенного API для @Entity-level CHECK):
 *  - I-23: валюта счёта неизменна после первой операции по нему (или после появления повторяющегося правила, A1.6).
 *  - I-1/I-2: [Account.openingBalance] — Money той же валюты, что и счёт (проверяется в
 *    [com.corriente.data.model.toEntity], здесь дополнительно на входе конструктора).
 */
class AccountRepository(private val dao: AccountDao) {

    fun observeActive(): Flow<List<Account>> = dao.observeActive().map { list -> list.map { it.toDomain() } }

    fun observeArchived(): Flow<List<Account>> = dao.observeArchived().map { list -> list.map { it.toDomain() } }

    /** Все счета, включая архивные — для показа названий в списке операций (T1.6). */
    fun observeAll(): Flow<List<Account>> = dao.observeAll().map { list -> list.map { it.toDomain() } }

    suspend fun getById(id: String): Account? = dao.getById(id)?.toDomain()

    /** I-23: пока false — поле валюты счёта ещё можно редактировать, после — заблокировано навсегда. */
    suspend fun hasTransactions(id: String): Boolean = dao.hasTransactions(id)

    /** A1.6: операции или повторяющиеся правила — валюта счёта уже «историческая». */
    suspend fun isInUse(id: String): Boolean = dao.isInUse(id)

    suspend fun create(
        name: String,
        currency: CurrencyCode,
        kind: AccountKind,
        openingBalance: Money,
        color: Int,
        icon: String? = null,
        includeInTotal: Boolean = true,
    ): Account {
        require(openingBalance.currency == currency) {
            "Opening balance currency ${openingBalance.currency} does not match $currency"
        }
        val account = Account(
            id = UUID.randomUUID().toString(),
            name = name,
            currency = currency,
            kind = kind,
            openingBalance = openingBalance,
            color = color,
            icon = icon,
            displayOrder = 0,
            isArchived = false,
            includeInTotal = includeInTotal,
        )
        dao.insert(account.toEntity())
        return account
    }

    /**
     * Имя, вид оформления (цвет/иконка) и участие в итоге. Валюту и остаток этим методом не
     * тронуть. F3.3: цвет и иконка передаются явно — раньше метод принимал `color = 0`/`icon = null`
     * вслепую и любая правка счёта их сбрасывала.
     */
    suspend fun update(id: String, name: String, color: Int, icon: String?, includeInTotal: Boolean) = dao.writeAccount {
        val existing = requireNotNull(dao.getById(id)) { "Account $id not found" }
        dao.update(existing.copy(name = name, color = color, icon = icon, includeInTotal = includeInTotal))
    }

    /**
     * Валюта и начальный остаток счёта. I-23: разрешено только пока у счёта нет ни одной
     * операции — после первой операции и валюта, и остаток становятся историческими фактами.
     * Отказ здесь работает независимо от того, позволяет ли экран нажать на поле валюты.
     */
    suspend fun setCurrencyAndOpeningBalanceBeforeFirstUse(
        id: String,
        newCurrency: CurrencyCode,
        newOpeningBalance: Money,
    ) = dao.writeAccount {
        require(newOpeningBalance.currency == newCurrency) {
            "Opening balance currency ${newOpeningBalance.currency} does not match $newCurrency"
        }
        check(!dao.isInUse(id)) {
            "Cannot change currency of account $id: it has transactions or recurring rules (I-23)"
        }
        val existing = requireNotNull(dao.getById(id)) { "Account $id not found" }
        dao.update(
            existing.copy(
                currencyCode = newCurrency.code,
                openingBalanceMinor = newOpeningBalance.amount.raw,
            )
        )
    }

    /** Архивирование — единственный способ убрать счёт из активных, если у него есть операции. */
    suspend fun archive(id: String) = dao.writeAccount {
        val existing = requireNotNull(dao.getById(id)) { "Account $id not found" }
        dao.update(existing.copy(isArchived = true))
    }

    suspend fun unarchive(id: String) = dao.writeAccount {
        val existing = requireNotNull(dao.getById(id)) { "Account $id not found" }
        dao.update(existing.copy(isArchived = false))
    }

    /** Чем занят счёт (A1.7): операции и/или повторяющиеся правила. */
    suspend fun blockers(id: String): Set<DeleteBlocker> = buildSet {
        if (dao.hasTransactions(id)) add(DeleteBlocker.TRANSACTIONS)
        if (dao.hasRecurrences(id)) add(DeleteBlocker.RECURRENCES)
    }

    /** Физическое удаление разрешено только для неиспользуемого счёта — иначе [DeleteResult.Blocked], см. [archive]. */
    suspend fun deleteIfUnused(id: String): DeleteResult {
        val existing = dao.getById(id) ?: return DeleteResult.NotFound
        val reasons = blockers(id)
        if (reasons.isNotEmpty()) return DeleteResult.Blocked(reasons)
        dao.delete(existing)
        return DeleteResult.Deleted
    }
}
