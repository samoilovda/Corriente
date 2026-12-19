package com.corriente.app.ui.accounts

import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.corriente.app.R
import com.corriente.app.ui.categories.CategoryPalette
import com.corriente.app.ui.common.InvalidInputException
import com.corriente.app.ui.common.WritingViewModel
import com.corriente.app.ui.common.blockedMessage
import com.corriente.app.ui.common.parseAmount
import com.corriente.app.ui.common.uiMessage
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.model.Account
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.DeleteResult
import com.corriente.data.repository.TxnRepository
import com.corriente.data.usecase.AccountBalanceUseCase
import com.corriente.data.usecase.totalsByCurrency
import com.corriente.money.Currency
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate

/** Счёт вместе с его валютой — [Currency] нужна для форматирования сумм (MoneyFormatter). */
data class AccountRow(
    val account: Account,
    val currency: Currency,
    val balance: Money? = null,
    val projectedBalance: Money? = null,
)

/**
 * Счета одной валюты и итог по ней (T1.7). [total] = null, если ни один счёт валюты не помечен
 * `include_in_total`. Разные валюты — разные группы; складывать их между собой невозможно (I-8).
 */
data class CurrencyBalanceGroup(
    val currency: Currency,
    val rows: List<AccountRow>,
    val total: Money?,
)

/** UI-2.5: карточка итога по одной валюте — берётся прямо из группы, отдельных вычислений нет (I-8). */
data class CurrencyCard(val code: String, val symbol: String, val currency: Currency, val total: Money?)

fun currencyCards(groups: List<CurrencyBalanceGroup>): List<CurrencyCard> =
    groups.map { CurrencyCard(it.currency.code.code, it.currency.symbol, it.currency, it.total) }

data class AccountsUiState(
    val groups: List<CurrencyBalanceGroup> = emptyList(),
    val archived: List<AccountRow> = emptyList(),
    val activeCurrencies: List<Currency> = emptyList(),
    val balanceDate: LocalDate? = null,
)

/** Форма создания/редактирования счёта: значения ровно как их ввёл пользователь. */
data class AccountForm(
    val name: String,
    val currency: CurrencyCode,
    val kind: AccountKind,
    val openingBalanceText: String,
    val includeInTotal: Boolean,
    val color: Int = CategoryPalette.first(),
    val icon: String? = null,
)

/**
 * Открытый редактор счёта. [editingId] = null — создание нового. [currencyLocked] = у счёта
 * уже есть операции: валюта и начальный остаток стали историческими фактами, поля недоступны (I-23).
 */
data class AccountEditor(
    val editingId: String?,
    val currencyLocked: Boolean,
    val name: String,
    val currency: CurrencyCode?,
    val kind: AccountKind,
    val openingBalanceText: String,
    val includeInTotal: Boolean,
    val color: Int,
    val icon: String,
)

private fun fallbackCurrency(code: CurrencyCode): Currency =
    Currency(code, minorUnits = 2, displayScale = 2, symbol = code.code)

private fun AccountsUiState.activeRow(id: String): AccountRow? =
    groups.asSequence().flatMap { it.rows.asSequence() }.firstOrNull { it.account.id == id }

private fun Account.toRow(currenciesByCode: Map<String, Currency>): AccountRow =
    AccountRow(this, currenciesByCode[currency.code] ?: fallbackCurrency(currency))

/** Остаток может быть отрицательным. Только пустой начальный остаток означает ноль. */
internal fun openingBalanceMinor(text: String, currency: Currency): Minor? {
    val value = text.trim()
    if (value.isEmpty()) return Minor(0)
    val negative = value.first() in "-−–"
    val digits = if (negative) value.drop(1) else value
    if (digits.firstOrNull()?.isWhitespace() == true) return null
    val magnitude = parseAmount(digits, currency) ?: return null
    return if (negative) Minor(Math.negateExact(magnitude.raw)) else magnitude
}

/**
 * Минорные единицы → строка для поля ввода ("1234.56", без группировки и символа), такая, что
 * [openingBalanceMinor] разбирает её обратно в то же число. Отрицательный остаток сохраняет знак.
 */
internal fun openingBalanceText(minor: Minor, currency: Currency): String {
    if (minor.raw == 0L) return ""
    val negative = minor.raw < 0
    val digits = (if (negative) Math.negateExact(minor.raw) else minor.raw).toString().padStart(currency.minorUnits + 1, '0')
    val body = if (currency.minorUnits == 0) {
        digits
    } else {
        "${digits.dropLast(currency.minorUnits)}.${digits.takeLast(currency.minorUnits)}"
    }
    return if (negative) "-$body" else body
}

/** Поле суммы осмысленно, только если в нём есть цифра: «-», «abc» не должны превращаться в тихий ноль. */
internal fun hasAmountDigits(text: String): Boolean = text.any { it in '0'..'9' }

/**
 * Корректировка баланса, которую сейчас вводит пользователь: счёт, его валюта и расчётный остаток **на сегодня**
 * ([balance]). Операции с будущей датой в нём не учтены — их сумма в [upcoming] (иначе поправка «съела» бы их).
 */
data class AdjustTarget(
    val account: Account,
    val currency: Currency,
    val balance: Money,
    val date: LocalDate,
    val upcoming: Money? = null,
)

class AccountsViewModel(
    private val accounts: AccountRepository,
    private val currencies: CurrencyRepository,
    balances: AccountBalanceUseCase,
    private val txns: TxnRepository? = null,
    private val today: () -> LocalDate = LocalDate::now,
) : WritingViewModel() {

    private val currentDay = MutableStateFlow(today())

    fun refreshToday() {
        currentDay.value = today()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<AccountsUiState> = combine(
        currentDay.flatMapLatest { day -> balances.observeBalancesThrough(day).map { day to it } },
        accounts.observeArchived(),
        currencies.observeAll(),
        currencies.observeActive(),
    ) { (day, accountBalances), archived, allCurrencies, activeCurrencies ->
        val byCode = allCurrencies.associateBy { it.code.code }
        val totals = totalsByCurrency(accountBalances)
        val groups = accountBalances.groupBy { it.account.currency }.entries
            .sortedBy { it.key.code }
            .map { (code, group) ->
                val currency = byCode[code.code] ?: fallbackCurrency(code)
                CurrencyBalanceGroup(
                    currency = currency,
                    rows = group.sortedBy { it.account.displayOrder }
                        .map { (account, balance, fullBalance) ->
                            AccountRow(account, currency, balance, fullBalance.takeIf { it != balance })
                        },
                    total = totals[code],
                )
            }
        AccountsUiState(
            groups = groups,
            archived = archived.map { it.toRow(byCode) },
            activeCurrencies = activeCurrencies,
            balanceDate = day,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AccountsUiState())

    private val _editor = MutableStateFlow<AccountEditor?>(null)
    val editor: StateFlow<AccountEditor?> = _editor

    fun startCreate() {
        _editor.value = AccountEditor(
            editingId = null,
            currencyLocked = false,
            name = "",
            currency = uiState.value.activeCurrencies.firstOrNull()?.code,
            kind = AccountKind.CASH,
            openingBalanceText = "",
            includeInTotal = true,
            color = CategoryPalette.first(),
            icon = "",
        )
    }

    fun startEdit(account: Account) {
        viewModelScope.launch {
            val currency = currencies.getByCode(account.currency) ?: fallbackCurrency(account.currency)
            _editor.value = AccountEditor(
                editingId = account.id,
                currencyLocked = accounts.isInUse(account.id),
                name = account.name,
                currency = account.currency,
                kind = account.kind,
                openingBalanceText = openingBalanceText(account.openingBalance.amount, currency),
                includeInTotal = account.includeInTotal,
                color = account.color.takeIf { it != 0 } ?: CategoryPalette.first(),
                icon = account.icon.orEmpty(),
            )
        }
    }

    fun closeEditor() {
        _editor.value = null
    }

    private val adjustAccountId = MutableStateFlow<String?>(null)
    private val _adjustBalanceChanged = MutableStateFlow(false)
    val adjustBalanceChanged: StateFlow<Boolean> = _adjustBalanceChanged
    val adjust: StateFlow<AdjustTarget?> = combine(adjustAccountId, uiState) { id, state ->
        val day = state.balanceDate ?: return@combine null
        val row = id?.let(state::activeRow) ?: return@combine null
        val balance = row.balance ?: return@combine null
        AdjustTarget(row.account, row.currency, balance, day, row.projectedBalance?.minus(balance))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun startAdjust(accountId: String) {
        if (uiState.value.activeRow(accountId) != null) {
            _adjustBalanceChanged.value = false
            adjustAccountId.value = accountId
        }
    }

    fun closeAdjust() {
        adjustAccountId.value = null
        _adjustBalanceChanged.value = false
    }

    /**
     * Записать корректировку так, чтобы остаток счёта стал [actualText] (поле «фактический остаток», знак «−» —
     * долг). Разница с расчётным остатком сохраняется как отдельная запись, не доход и не расход.
     * @return false, если число не разобрано или запись уже идёт; совпадающий остаток просто закрывает диалог.
     */
    fun saveAdjust(actualText: String): Boolean = adjust.value?.let { saveAdjust(actualText, it) } ?: false

    internal fun saveAdjust(actualText: String, target: AdjustTarget): Boolean {
        if (target.account.id != adjustAccountId.value) return false
        val repo = txns ?: return false
        if (!hasAmountDigits(actualText)) return false
        if (target.date != today()) {
            refreshToday()
            return false
        }
        val actual = Money(openingBalanceMinor(actualText, target.currency) ?: return false, target.currency.code)
        // W3: повторный тап до конца записи не пишет вторую поправку от того же остатка.
        return launchWrite(
            onError = { uiMessage(R.string.adjust_error_save) },
            key = WRITE_ADJUST,
        ) {
            val saved = repo.adjustBalanceIfUnchanged(target.account.id, target.balance, actual, target.date)
            if (adjustAccountId.value == target.account.id) {
                if (saved) closeAdjust() else _adjustBalanceChanged.value = true
            }
        }
    }

    /** @return false, если форма невалидна (пустое имя или не выбрана валюта) — редактор остаётся открыт. */
    fun save(form: AccountForm): Boolean {
        if (form.name.isBlank()) return false
        val editor = _editor.value

        launchWrite(
            onError = { (it as? InvalidInputException)?.ui ?: uiMessage(R.string.accounts_error_save) },
            onSuccess = { _editor.value = null },
        ) {
            val currency = currencies.getByCode(form.currency) ?: fallbackCurrency(form.currency)
            val minor = openingBalanceMinor(form.openingBalanceText, currency)
                ?: throw InvalidInputException(uiMessage(R.string.amount_invalid))
            val money = Money(minor, form.currency)
            val id = editor?.editingId
            val icon = form.icon?.trim()?.ifBlank { null }
            if (id == null) {
                accounts.create(
                    name = form.name.trim(),
                    currency = form.currency,
                    kind = form.kind,
                    openingBalance = money,
                    color = form.color,
                    icon = icon,
                    includeInTotal = form.includeInTotal,
                )
            } else {
                accounts.update(id, form.name.trim(), form.color, icon, form.includeInTotal)
                if (editor.currencyLocked.not()) {
                    // Гонка: пока редактор был открыт, по счёту могла появиться операция —
                    // тогда валюта уже исторический факт (I-23), меняем только имя и флаги.
                    if (accounts.isInUse(id)) {
                        postMessage(R.string.accounts_error_currency_fixed)
                    } else {
                        accounts.setCurrencyAndOpeningBalanceBeforeFirstUse(id, form.currency, money)
                    }
                }
            }
        }
        return true
    }

    fun archive(id: String) {
        launchWrite(onError = { uiMessage(R.string.accounts_error_archive) }) { accounts.archive(id) }
    }

    fun unarchive(id: String) {
        launchWrite(onError = { uiMessage(R.string.accounts_error_unarchive) }) { accounts.unarchive(id) }
    }

    /** A2.2: закрывает редактор только при удалении; отказ репозитория — сообщение с причиной. */
    fun deleteIfUnused(id: String) {
        launchWrite(onError = { uiMessage(R.string.accounts_error_delete) }) {
            when (val result = accounts.deleteIfUnused(id)) {
                DeleteResult.Deleted, DeleteResult.NotFound -> closeEditor()
                is DeleteResult.Blocked -> postMessage(result.reasons.blockedMessage(forAccount = true))
            }
        }
    }

    companion object {
        /** Ключ записи корректировки для [writing] (W3). */
        const val WRITE_ADJUST = "adjust"

        fun factory(
            accounts: AccountRepository,
            currencies: CurrencyRepository,
            balances: AccountBalanceUseCase,
            txns: TxnRepository? = null,
        ) = viewModelFactory {
            initializer { AccountsViewModel(accounts, currencies, balances, txns) }
        }
    }
}
