package com.corriente.app.ui.txnentry

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.corriente.app.R
import com.corriente.app.ui.common.CategoryEdit
import com.corriente.app.ui.common.CategoryEditUndoViewModel
import com.corriente.app.ui.common.WritingViewModel
import com.corriente.app.ui.common.uiMessage
import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.model.Account
import com.corriente.data.model.Category
import com.corriente.data.model.Txn
import com.corriente.data.model.toEntity
import com.corriente.data.quickentry.FREQUENT_ENTRIES_WINDOW_DAYS
import com.corriente.data.quickentry.FREQUENT_ENTRY_SUGGESTIONS_LIMIT
import com.corriente.data.quickentry.FrequentEntry
import com.corriente.data.quickentry.FrequentEntryKind
import com.corriente.data.quickentry.FavouriteCategories
import com.corriente.data.quickentry.InMemoryFavouriteCategories
import com.corriente.data.quickentry.InMemoryPinnedEntries
import com.corriente.data.quickentry.favouritesOfKind
import com.corriente.data.quickentry.PINNED_ENTRIES_LIMIT
import com.corriente.data.quickentry.PinnedEntries
import com.corriente.data.quickentry.QuickEntrySlot
import com.corriente.data.quickentry.mergePinnedAndFrequent
import com.corriente.data.quickentry.frequentEntries
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.CategoryRepository
import com.corriente.data.repository.CurrencyRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.money.AmountInput
import com.corriente.money.CalcOp
import com.corriente.money.Currency
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import com.corriente.money.MoneyFormatter
import com.corriente.money.applyCalcOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

/** Расход или доход. Перевод — отдельный поток ввода (T2.1). */
enum class EntryKind { EXPENSE, INCOME }

/** Где хранится последний выбранный при записи счёт; в приложении — на устройстве ([com.corriente.app.UiPrefs]). */
interface LastAccountStore {
    fun get(): String?
    fun set(accountId: String)

    object None : LastAccountStore {
        override fun get(): String? = null
        override fun set(accountId: String) = Unit
    }
}

/** Счёт как вариант выбора в форме — с уже разрешённой [Currency] для клавиатуры и показа. */
data class AccountOption(val id: String, val name: String, val currency: Currency, val isArchived: Boolean = false)

/**
 * R2.2: шаблон быстрого ввода для строки «частые» — с уже разрешёнными для показа именем
 * категории/счёта и отформатированной суммой (I-1: деньги в UI-state — строка).
 */
data class FrequentOption(
    val entry: FrequentEntry,
    val label: String,
    val amountText: String,
    /** E1: закреплён пользователем — показывается первым и не пропадает из строки. */
    val isPinned: Boolean = false,
)

data class TxnEntryUiState(
    val kind: EntryKind = EntryKind.EXPENSE,
    val amount: AmountInput = AmountInput.empty(),
    val calcAcc: Long? = null,
    val calcOp: CalcOp? = null,
    val accounts: List<AccountOption> = emptyList(),
    val selectedAccountId: String? = null,
    val categories: List<Category> = emptyList(),
    /** Избранные категории выбранного вида для закреплённой строки; [favouritesEnabled] — настройка включена. */
    val favouritesEnabled: Boolean = false,
    val favouriteCategories: List<Category> = emptyList(),
    val selectedCategoryId: String? = null,
    val date: LocalDate = LocalDate.now(),
    val note: String = "",
    /** F2.5: false до первой эмиссии репозиториев — экран не показывает ни форму, ни «нет счетов». */
    val loaded: Boolean = false,
    /** R2.2: строка «частые» над клавиатурой — пусто при редактировании существующей операции. */
    val frequentOptions: List<FrequentOption> = emptyList(),
    /** Запись в полёте — экран обязан отключить «Сохранить» на это время (см. [Form.saving]). */
    val saving: Boolean = false,
    /** A0.2: последнее нажатие «+ − × ÷ =» дало результат вне допустимого диапазона — форма не менялась. */
    val calcOverflow: Boolean = false,
    /** U06: форма отличается от исходной (новой пустой, заполненной из «повторить»/кольца или редактируемой). */
    val dirty: Boolean = false,
) {
    val selectedAccount: AccountOption? get() = accounts.firstOrNull { it.id == selectedAccountId }
    val currency: Currency? get() = selectedAccount?.currency

    /** F2.8: калькулятор посчитал результат ≤ 0 — держим его, не обнуляем молча. */
    val heldResult: Long? get() = if (calcOp == null && calcAcc != null && amount.isEmpty) calcAcc else null

    /** Показ поля суммы: «1250 + 320», пока операция не завершена. */
    val amountText: String
        get() {
            val currency = currency ?: return amount.displayText()
            heldResult?.let { return majorText(it, currency) }
            val operand = amount.displayText()
            if (calcAcc == null || calcOp == null) return operand
            return "${majorText(calcAcc, currency)} ${calcOp.symbol} $operand"
        }

    /**
     * Отображение накопителя калькулятора. Он может быть отрицательным (напр. «5 − 10» и ещё «− 3»),
     * а [AmountInput.fromMinor] принимает только неотрицательное (знак — в типе операции, I-1),
     * поэтому знак выносим в строку сами.
     */
    private fun majorText(minor: Long, currency: Currency): String {
        val magnitude = AmountInput.fromMinor(Minor(kotlin.math.abs(minor)), currency).displayText()
        return if (minor < 0) "−$magnitude" else magnitude
    }

    val hasPendingCalc: Boolean get() = calcAcc != null && calcOp != null

    /** Итоговая сумма с учётом незавершённой операции калькулятора. */
    fun resolvedMinor(): Minor? {
        val currency = currency ?: return null
        heldResult?.let { return Minor(it) }
        val operand = amount.toMinorOrNull(currency) ?: if (hasPendingCalc) Minor(0) else return null
        return if (calcAcc != null && calcOp != null) {
            // A0.2: переполнение — не исключение (resolvedMinor зовут combine и композиция), а «нет суммы».
            applyCalcOrNull(Minor(calcAcc), calcOp, operand, currency.minorUnits)
        } else {
            operand
        }
    }

    /** I-1: знак не вводится; проверяем лишь, что сумма положительна и счёт выбран. */
    val canSave: Boolean
        get() {
            if (currency == null) return false
            return (resolvedMinor()?.raw ?: 0) > 0
        }

    /** F2.8: показать подсказку «сумма должна быть больше нуля», когда результат ≤ 0. */
    val nonPositiveResult: Boolean get() = resolvedMinor()?.let { it.raw <= 0 } == true
}

private fun entryKindToCategoryKind(kind: EntryKind): CategoryKind = when (kind) {
    EntryKind.EXPENSE -> CategoryKind.EXPENSE
    EntryKind.INCOME -> CategoryKind.INCOME
}

/** Снимок исходной строки в типах, которые сохраняет SavedStateHandle. */
private fun Txn.entrySnapshot(): ArrayList<String?> = toEntity().run {
    arrayListOf(
        id, kind.name, date, createdAt.toString(), updatedAt.toString(), accountId,
        amountMinor.toString(), currencyCode, categoryId, note, importBatchId, importHash,
    )
}

class TxnEntryViewModel(
    private val txns: TxnRepository,
    private val accounts: AccountRepository,
    private val categories: CategoryRepository,
    private val currencies: CurrencyRepository,
    private val editingTxnId: String? = null,
    initialKind: EntryKind = EntryKind.EXPENSE,
    private val today: () -> LocalDate = LocalDate::now,
    /** Тап по категории на главном экране: ввод сразу с этой категорией (и счётом, если на главном выбран счёт). */
    private val initialCategoryId: String? = null,
    private val initialAccountId: String? = null,
    /** UI-3.2: «Повторить» — форма заполняется как у этой операции, дата — сегодня (сама операция не меняется). */
    private val repeatTxnId: String? = null,
    /**
     * R5.4: форма живёт здесь, а не только в [form] — `SavedStateHandle` переживает убийство
     * процесса («Не сохранять действия» в параметрах разработчика), обычный `MutableStateFlow`
     * внутри ViewModel нет. Часть уже подключённого `lifecycle-viewmodel` (ROADMAP.md §7,
     * R5.4) — новой зависимости не требует.
     */
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    /** E1: закреплённые шаблоны; по умолчанию — в памяти (постоянное хранилище передаёт [factory]). */
    private val pinnedEntries: PinnedEntries = InMemoryPinnedEntries(),
    private val favouriteCategories: FavouriteCategories = InMemoryFavouriteCategories(),
    /** Счёт (а с ним и валюта) последней записанной операции: новая форма открывается с ним. */
    private val lastAccount: LastAccountStore = LastAccountStore.None,
    private val categoryUndo: CategoryEditUndoViewModel? = null,
) : WritingViewModel() {

    private data class Form(
        val kind: EntryKind,
        val amount: AmountInput = AmountInput.empty(),
        val calcAcc: Long? = null,
        val calcOp: CalcOp? = null,
        val selectedAccountId: String? = null,
        val selectedCategoryId: String? = null,
        val date: LocalDate,
        val note: String = "",
        /** Запись уже в полёте — [save] обязан игнорировать повторный вызов, пока она не завершится
         *  (двойной тап до навигации прочь с экрана иначе создавал вторую операцию). Не зеркалится
         *  в [SavedStateHandle] — переживший процесс перезапуск обязан начинать не-«в записи». */
        val saving: Boolean = false,
        /** A0.2: сообщение «Слишком большое число»; сбрасывается любым следующим вводом. */
        val calcOverflow: Boolean = false,
    )

    /** Ключи в [savedStateHandle] — префикс на случай, если когда-нибудь появится общий Bundle. */
    private object SavedKeys {
        const val KIND = "txn_entry.kind"
        const val AMOUNT_TEXT = "txn_entry.amount_text"
        const val CALC_ACC = "txn_entry.calc_acc"
        const val CALC_OP = "txn_entry.calc_op"
        const val ACCOUNT_ID = "txn_entry.account_id"
        const val CATEGORY_ID = "txn_entry.category_id"
        const val DATE = "txn_entry.date"
        const val NOTE = "txn_entry.note"
        /** U06: отпечаток исходной формы — «есть изменения» переживает и пересоздание процесса. */
        const val INITIAL = "txn_entry.initial"
        const val ENTRY_SNAPSHOT = "txn_entry.entry_snapshot"
    }

    /** U06: всё, что вводит пользователь; служебные флаги (saving, calcOverflow) не в счёт. */
    private fun Form.fingerprint(): String =
        listOf(kind.name, amount.displayText(), calcAcc, calcOp?.name, selectedAccountId, selectedCategoryId, date, note)
            .joinToString("\u0000")

    /** U06: отпечаток исходной формы; `null`, пока она не загружена — до этого форма не «грязная». */
    private val initialFingerprint = MutableStateFlow<String?>(null)

    private fun persistForm(f: Form) {
        savedStateHandle[SavedKeys.KIND] = f.kind.name
        savedStateHandle[SavedKeys.AMOUNT_TEXT] = f.amount.displayText()
        savedStateHandle[SavedKeys.CALC_ACC] = f.calcAcc
        savedStateHandle[SavedKeys.CALC_OP] = f.calcOp?.name
        savedStateHandle[SavedKeys.ACCOUNT_ID] = f.selectedAccountId
        savedStateHandle[SavedKeys.CATEGORY_ID] = f.selectedCategoryId
        savedStateHandle[SavedKeys.DATE] = f.date.toString()
        savedStateHandle[SavedKeys.NOTE] = f.note
    }

    private val form = MutableStateFlow(Form(kind = initialKind, date = today()))

    private val _finished = MutableStateFlow(false)
    val finished: StateFlow<Boolean> = _finished

    private var openedTxn: Txn? = null

    /**
     * R5.3: операция, только что удалённая с этого экрана и ещё не подтверждённая
     * бесповоротно — снекбар держит её в памяти на [UNDO_WINDOW_MS], пока не истечёт таймер
     * или пользователь не нажмёт «Отменить». Удаление из БД уже произошло (I-22: физическое,
     * без флагов) — это только копия для возможной отмены.
     */
    private val _pendingUndo = MutableStateFlow<Txn?>(null)
    val pendingUndo: StateFlow<Txn?> = _pendingUndo

    private var undoJob: Job? = null

    val isEditing: Boolean get() = editingTxnId != null

    init {
        viewModelScope.launch {
            // R5.4: сперва восстанавливаем форму — из SavedStateHandle предыдущей жизни
            // процесса (важнее свежей загрузки из БД: непроверенные правки не теряются) либо
            // из БД при редактировании — и только ПОТОМ включаем зеркалирование формы в
            // SavedStateHandle. Иначе первая (пустая) эмиссия `form` затирала бы сохранённое
            // состояние раньше, чем `restoreFormFromSavedState` успевает его прочитать.
            val restored = savedStateHandle.get<String>(SavedKeys.KIND) != null
            when {
                restored -> {
                    editingTxnId?.let { txns.getById(it) }?.let { existing ->
                        val snapshot = savedStateHandle.get<ArrayList<String?>>(SavedKeys.ENTRY_SNAPSHOT)
                        val matches = if (snapshot != null) {
                            existing.entrySnapshot() == snapshot
                        } else {
                            // У старого черновика сохранился только отпечаток исходных полей.
                            val initial = savedStateHandle.get<String>(SavedKeys.INITIAL)
                            initial != null && prefillEntry(existing)?.fingerprint() == initial
                        }
                        if (matches) rememberOpenedTxn(existing)
                    }
                    form.value = restoreFormFromSavedState()
                }
                repeatTxnId != null && editingTxnId == null -> {
                    txns.getById(repeatTxnId)?.let { prefillEntry(it) }?.let {
                        form.value = it.copy(date = today())
                    }
                }
                editingTxnId != null -> {
                    txns.getById(editingTxnId)?.let { existing ->
                        prefillEntry(existing)?.let {
                            rememberOpenedTxn(existing)
                            form.value = it
                        }
                    }
                }
            }

            // R5.4: автоподстановку «первого активного счёта» (раньше она жила только в
            // производном uiState) фиксируем в самой форме — иначе счёт по умолчанию не
            // попадёт в SavedStateHandle и потеряется вместе с процессом. При редактировании
            // счёт уже задан из операции.
            if (editingTxnId == null && !restored) {
                val presetAccount = initialAccountId?.let { id -> accounts.observeActive().first().firstOrNull { it.id == id } }
                form.update {
                    it.copy(
                        selectedCategoryId = initialCategoryId ?: it.selectedCategoryId,
                        selectedAccountId = presetAccount?.id ?: it.selectedAccountId,
                    )
                }
            }
            if (editingTxnId == null && form.value.selectedAccountId == null) {
                val active = accounts.observeActive().first()
                (active.firstOrNull { it.id == lastAccount.get() } ?: active.firstOrNull())?.let { default ->
                    form.update { if (it.selectedAccountId == null) it.copy(selectedAccountId = default.id) else it }
                }
            }

            // U06: исходное состояние — после всех автоподстановок, до первого действия пользователя.
            val initial = savedStateHandle.get<String>(SavedKeys.INITIAL) ?: form.value.fingerprint()
            // Восстановленный черновик без исходного отпечатка не может заменить им снимок операции.
            if (!restored || editingTxnId == null) savedStateHandle[SavedKeys.INITIAL] = initial
            initialFingerprint.value = initial

            // R5.4: каждое изменение формы зеркалится в SavedStateHandle — переживает и
            // сворачивание с пересозданием процесса, и обычный поворот экрана.
            form.collect(::persistForm)
        }
    }

    private fun rememberOpenedTxn(txn: Txn) {
        openedTxn = txn
        savedStateHandle[SavedKeys.ENTRY_SNAPSHOT] = txn.entrySnapshot()
    }

    private suspend fun prefillEntry(txn: Txn): Form? {
        val (kind, accountId, amount, categoryId) = when (txn) {
            is Txn.Expense -> Quad(EntryKind.EXPENSE, txn.accountId, txn.amount, txn.categoryId)
            is Txn.Income -> Quad(EntryKind.INCOME, txn.accountId, txn.amount, txn.categoryId)
            is Txn.Transfer, is Txn.Adjustment -> return null
        }
        val currency = currencies.getByCode(amount.currency)
            ?: Currency(amount.currency, minorUnits = 2, displayScale = 2, symbol = amount.currency.code)
        return Form(
            kind = kind,
            amount = AmountInput.fromMinor(amount.amount, currency),
            selectedAccountId = accountId,
            selectedCategoryId = categoryId,
            date = txn.date,
            note = txn.note.orEmpty(),
        )
    }

    /**
     * R5.4: сумма хранится как её [AmountInput.displayText] — тот же приём, что уже используется
     * при смене счёта в [selectAccount] (`AmountInput.fromText(f.amount.displayText(), ...)`),
     * только валюта здесь берётся из счёта, восстановленного из того же SavedStateHandle.
     */
    private suspend fun restoreFormFromSavedState(): Form {
        val kind = savedStateHandle.get<String>(SavedKeys.KIND)?.let(EntryKind::valueOf) ?: EntryKind.EXPENSE
        val accountId = savedStateHandle.get<String>(SavedKeys.ACCOUNT_ID)
        val account = accountId?.let { accounts.getById(it) }
        val currency = account?.let {
            currencies.getByCode(it.currency)
                ?: Currency(it.currency, minorUnits = 2, displayScale = 2, symbol = it.currency.code)
        }
        val amountText = savedStateHandle.get<String>(SavedKeys.AMOUNT_TEXT).orEmpty()
        return Form(
            kind = kind,
            amount = if (currency != null) AmountInput.fromText(amountText, currency) else AmountInput.empty(),
            calcAcc = savedStateHandle.get<Long>(SavedKeys.CALC_ACC),
            calcOp = savedStateHandle.get<String>(SavedKeys.CALC_OP)?.let(CalcOp::valueOf),
            selectedAccountId = accountId,
            selectedCategoryId = savedStateHandle.get<String>(SavedKeys.CATEGORY_ID),
            date = savedStateHandle.get<String>(SavedKeys.DATE)?.let(LocalDate::parse) ?: today(),
            note = savedStateHandle.get<String>(SavedKeys.NOTE).orEmpty(),
        )
    }

    private data class Quad(
        val kind: EntryKind,
        val accountId: String,
        val amount: Money,
        val categoryId: String?,
    )

    /**
     * R2.2/A2.11: «частые» — отдельный поток от окна последних [FREQUENT_ENTRIES_WINDOW_DAYS] дней, пересчитывается
     * только при изменении операций, а не на каждую нажатую цифру (раньше `frequentEntries` считался внутри `combine`
     * вместе с `form`). Только для нового ввода — при редактировании строка «частые» не нужна.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val frequent: Flow<List<QuickEntrySlot>> = if (editingTxnId == null) {
        val now = today()
        combine(
            txns.observeRange(now.minusDays(FREQUENT_ENTRIES_WINDOW_DAYS), now)
                .map { frequentEntries(it, now, FREQUENT_ENTRY_SUGGESTIONS_LIMIT) }
                .distinctUntilChanged(),
            pinnedEntries.pinned,
        ) { frequentList, pinnedList -> mergePinnedAndFrequent(pinnedList, frequentList) }
    } else {
        kotlinx.coroutines.flow.flowOf(emptyList())
    }

    val uiState: StateFlow<TxnEntryUiState> = combine(
        combine(form, initialFingerprint) { f, initial -> f to (initial != null && f.fingerprint() != initial) },
        accounts.observeAll(),
        currencies.observeAll(),
        categories.observeAllForLookup(),
        combine(frequent, favouriteCategories.state) { slots, favourites -> slots to favourites },
    ) { (f, dirty), allAccounts, allCurrencies, allCategories, (frequentList, favouriteSettings) ->
        val byCode = allCurrencies.associateBy { it.code.code }
        fun option(account: Account) = AccountOption(
            id = account.id,
            name = account.name,
            currency = byCode[account.currency.code]
                ?: Currency(account.currency, minorUnits = 2, displayScale = 2, symbol = account.currency.code),
            isArchived = account.isArchived,
        )
        // F0.3: варианты — активные счета плюс архивный счёт редактируемой операции, чтобы
        // правка заметки/суммы не переносила операцию на чужой счёт.
        val editingAccountId = if (editingTxnId != null) f.selectedAccountId else null
        val options = (
            allAccounts.filterNot { it.isArchived } +
                allAccounts.filter { it.isArchived && it.id == editingAccountId }
            ).map(::option)
        val selectedAccountId = when {
            f.selectedAccountId != null && options.any { it.id == f.selectedAccountId } -> f.selectedAccountId
            editingTxnId == null -> options.firstOrNull()?.id
            else -> null // редактируем, а счёт операции удалён совсем — сохранение заблокировано
        }
        // F0.4: активные категории того же вида плюс архивная категория редактируемой операции,
        // чтобы правка суммы не обнуляла категорию.
        val editingCategoryId = if (editingTxnId != null) f.selectedCategoryId else null
        val kindCategories = allCategories.filter {
            it.kind == entryKindToCategoryKind(f.kind) && (!it.isArchived || it.id == editingCategoryId)
        }
        val activeAccountsById = allAccounts.filterNot { it.isArchived }.associateBy { it.id }
        val categoryNamesById = allCategories.associate { it.id to it.name }
        val frequentOptions = frequentList
            .mapNotNull { (entry, isPinned) ->
                val account = activeAccountsById[entry.accountId] ?: return@mapNotNull null
                val currencyMeta = byCode[entry.currencyCode]
                    ?: Currency(CurrencyCode(entry.currencyCode), minorUnits = 2, displayScale = 2, symbol = entry.currencyCode)
                val categoryName = entry.categoryId?.let(categoryNamesById::get)
                FrequentOption(
                    entry = entry,
                    label = categoryName?.let { "$it · ${account.name}" } ?: account.name,
                    amountText = MoneyFormatter.format(Money(Minor(entry.amountMinor), CurrencyCode(entry.currencyCode)), currencyMeta),
                    isPinned = isPinned,
                )
            }
        TxnEntryUiState(
            kind = f.kind,
            amount = f.amount,
            calcAcc = f.calcAcc,
            calcOp = f.calcOp,
            accounts = options,
            selectedAccountId = selectedAccountId,
            categories = kindCategories,
            favouritesEnabled = favouriteSettings.enabled,
            favouriteCategories = favouritesOfKind(favouriteSettings.ids, kindCategories.mapTo(HashSet()) { it.id })
                .mapNotNull { id -> kindCategories.firstOrNull { it.id == id } },
            selectedCategoryId = f.selectedCategoryId?.takeIf { id -> kindCategories.any { it.id == id } },
            date = f.date,
            note = f.note,
            loaded = true,
            frequentOptions = frequentOptions,
            saving = f.saving,
            calcOverflow = f.calcOverflow,
            dirty = dirty,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TxnEntryUiState(date = form.value.date))

    /**
     * Форму открыли вчера и вернулись сегодня: нетронутая новая операция получает сегодняшнюю дату, а не вчерашнюю.
     * Тронутую пользователем форму не меняем.
     */
    fun refreshToday() {
        if (editingTxnId != null || repeatTxnId != null || uiState.value.dirty) return
        val d = today()
        if (form.value.date == d) return
        form.update { it.copy(date = d) }
        val fingerprint = form.value.fingerprint()
        savedStateHandle[SavedKeys.INITIAL] = fingerprint
        initialFingerprint.value = fingerprint
    }

    fun setKind(kind: EntryKind) = form.update { it.copy(kind = kind, selectedCategoryId = null) }

    /**
     * R2.2: тап по «частым» — подставляет вид/счёт/категорию/сумму целиком, остаётся нажать
     * «Сохранить». Молча ничего не делает, если счёт шаблона уже недоступен (архивирован/удалён).
     */
    fun applyFrequent(option: FrequentOption) {
        val entry = option.entry
        val account = uiState.value.accounts.firstOrNull { it.id == entry.accountId } ?: return
        val kind = when (entry.kind) {
            FrequentEntryKind.EXPENSE -> EntryKind.EXPENSE
            FrequentEntryKind.INCOME -> EntryKind.INCOME
        }
        form.update {
            it.copy(
                kind = kind,
                selectedAccountId = entry.accountId,
                selectedCategoryId = entry.categoryId,
                amount = AmountInput.fromMinor(Minor(entry.amountMinor), account.currency),
                calcAcc = null,
                calcOp = null,
            )
        }
    }

    /**
     * E1: закрепить/снять шаблон. Лимит [com.corriente.data.quickentry.PINNED_ENTRIES_LIMIT] —
     * при переполнении показываем сообщение, закрепление не меняется.
     */
    fun togglePinned(option: FrequentOption) {
        if (!pinnedEntries.toggle(option.entry)) postMessage(R.string.txn_entry_pin_limit, PINNED_ENTRIES_LIMIT)
    }

    /** F2.8: набор новой цифры после удержанного результата ≤ 0 начинает ввод заново. */
    private fun Form.clearHeldResult(): Form =
        (if (calcOp == null && calcAcc != null) copy(calcAcc = null) else this).copy(calcOverflow = false)

    fun pressDigit(digit: Char) {
        val currency = uiState.value.currency ?: return
        form.update { it.clearHeldResult().let { f -> f.copy(amount = f.amount.appendDigit(digit, currency)) } }
    }

    fun pressDecimalPoint() {
        val currency = uiState.value.currency ?: return
        form.update { it.clearHeldResult().let { f -> f.copy(amount = f.amount.appendDecimalPoint(currency)) } }
    }

    fun pressBackspace() = form.update { it.clearHeldResult().let { f -> f.copy(amount = f.amount.backspace()) } }

    /** T5.5: калькулятор — «+»/«−». Завершает текущий операнд и начинает новый. */
    fun pressOp(op: CalcOp) {
        val currency = uiState.value.currency ?: return
        form.update { f ->
            val operand = f.amount.toMinorOrNull(currency) ?: Minor(f.calcAcc ?: 0)
            val newAcc = if (f.calcAcc != null && f.calcOp != null) {
                applyCalcOrNull(Minor(f.calcAcc), f.calcOp, operand, currency.minorUnits)
                    ?: return@update f.copy(calcOverflow = true)
            } else {
                operand
            }
            f.copy(amount = AmountInput.empty(), calcAcc = newAcc.raw, calcOp = op, calcOverflow = false)
        }
    }

    fun pressEquals() {
        val currency = uiState.value.currency ?: return
        form.update { f ->
            if (f.calcAcc == null || f.calcOp == null) return@update f
            val operand = f.amount.toMinorOrNull(currency) ?: Minor(0)
            val result = applyCalcOrNull(Minor(f.calcAcc), f.calcOp, operand, currency.minorUnits)
                ?: return@update f.copy(calcOverflow = true)
            // F2.8: результат ≤ 0 — держим как calcAcc без операции, показываем «−5» и блокируем
            // «Сохранить» с подсказкой; продолжение «+ 20 =» даёт «15».
            if (result.raw > 0) {
                f.copy(amount = AmountInput.fromMinor(result, currency), calcAcc = null, calcOp = null, calcOverflow = false)
            } else {
                f.copy(amount = AmountInput.empty(), calcAcc = result.raw, calcOp = null, calcOverflow = false)
            }
        }
    }

    fun selectAccount(id: String) {
        val state = uiState.value
        val newCurrency = state.accounts.firstOrNull { it.id == id }?.currency
        val oldCurrency = state.currency
        // Недосчитанное выражение («100 + 50») не теряем: считаем его в старой валюте и переносим результат.
        val resolved = if (state.hasPendingCalc && oldCurrency != null) {
            state.resolvedMinor()?.takeIf { it.raw > 0 }
        } else {
            null
        }
        form.update { f ->
            val base = if (resolved != null && oldCurrency != null) AmountInput.fromMinor(resolved, oldCurrency) else f.amount
            val amount = if (newCurrency != null) AmountInput.fromText(base.displayText(), newCurrency) else base
            f.copy(selectedAccountId = id, amount = amount, calcAcc = null, calcOp = null)
        }
    }

    /** U02: выбор категории только меняет поле; запись — отдельным явным действием [save]. */
    fun selectCategory(id: String?) = form.update { it.copy(selectedCategoryId = id) }

    fun selectDate(date: LocalDate) = form.update { it.copy(date = date) }

    fun selectYesterday() = selectDate(today().minusDays(1))

    fun setNote(note: String) = form.update { it.copy(note = note) }

    /**
     * @return false, если форма невалидна ИЛИ запись уже в полёте. При успехе выставляет
     * [finished] после записи. Гвард по [TxnEntryUiState.saving] — двойной тап по «Сохранить»
     * до навигации прочь с экрана иначе создавал вторую операцию (тот же класс бага, что
     * [com.corriente.app.quick.QuickEntryViewModel] уже гасит своим `saving`).
     */
    fun save(): Boolean = save(uiState.value.selectedCategoryId)

    /** Избранная категория в закреплённую строку; лимит — [com.corriente.data.quickentry.FAVOURITE_CATEGORIES_LIMIT] на вид. */
    fun addFavourite(id: String) {
        favouriteCategories.add(id, uiState.value.categories.mapTo(HashSet()) { it.id })
    }

    fun removeFavourite(id: String) = favouriteCategories.remove(id)

    /** Перетаскивание в панели категорий: новый порядок показанных категорий одного вида (хранится в БД, синхронизируется). */
    fun reorderCategories(orderedIds: List<String>) {
        launchWrite(onError = { uiMessage(R.string.categories_error_save) }) { categories.reorder(orderedIds) }
    }

    /**
     * Тап по категории при уже введённой сумме новой операции — сразу запись, как основная кнопка. Категорию
     * передаём в запись явно: [uiState] выводится из формы асинхронно и сразу после [selectCategory] её ещё не видит.
     * При правке существующей операции так же сохраняется смена категории — без нажатия «Сохранить»; повторный
     * выбор той же категории ничего не пишет.
     * @return true, если запись пошла; иначе категория просто выбрана (суммы нет, та же категория или запись уже в полёте).
     */
    fun selectCategoryAndSave(id: String?): Boolean {
        val previous = uiState.value.selectedCategoryId
        selectCategory(id)
        if (isEditing && id == previous) return false
        return save(id, quickCategoryEdit = isEditing)
    }

    private fun save(categoryId: String?, quickCategoryEdit: Boolean = false): Boolean {
        val state = uiState.value
        if (!state.canSave) return false
        val currency = state.currency ?: return false
        val accountId = state.selectedAccountId ?: return false
        val money = Money(state.resolvedMinor()!!, currency.code)
        val note = state.note.trim().ifBlank { null }
        if (!claimFormWrite()) return false
        launchWrite(
            onError = { error ->
                form.update { it.copy(saving = false) }
                uiMessage(
                    if (error is TxnRepository.EntryChangedException) R.string.txn_entry_conflict_title
                    else R.string.txn_entry_error_save,
                )
            },
            onSuccess = {
                if (editingTxnId == null) lastAccount.set(accountId)
                _finished.value = true
            },
        ) {
            if (editingTxnId != null) {
                val kind = if (state.kind == EntryKind.INCOME) TxnKind.INCOME else TxnKind.EXPENSE
                val expected = openedTxn ?: throw TxnRepository.EntryChangedException()
                val change = txns.updateEntryWithUndo(expected, accountId, money, categoryId, state.date, note, kind)
                if (quickCategoryEdit) {
                    categoryUndo?.offer(CategoryEdit(change))
                }
            } else {
                when (state.kind) {
                    EntryKind.EXPENSE -> txns.addExpense(accountId, money, categoryId, state.date, note)
                    EntryKind.INCOME -> txns.addIncome(accountId, money, categoryId, state.date, note)
                }.also { saved ->
                    // «Записано — Отменить» на экране операций: промах по соседней категории исправляется одним тапом.
                    val sign = if (state.kind == EntryKind.INCOME) "+" else "−"
                    com.corriente.app.ui.common.JustSaved.pending.value =
                        com.corriente.app.ui.common.JustSaved.Entry(saved.id, sign + MoneyFormatter.format(money, currency))
                }
            }
        }
        return true
    }

    internal fun reloadEditing() {
        val id = editingTxnId ?: return
        if (!claimFormWrite()) return
        launchWrite(onError = {
            form.update { it.copy(saving = false) }
            uiMessage(R.string.txn_entry_error_reload)
        }) {
            val current = requireNotNull(txns.getById(id))
            val fresh = requireNotNull(prefillEntry(current))
            val fingerprint = fresh.fingerprint()
            rememberOpenedTxn(current)
            persistForm(fresh)
            savedStateHandle[SavedKeys.INITIAL] = fingerprint
            initialFingerprint.value = fingerprint
            form.value = fresh
            consumeMessage()
        }
    }

    private fun claimFormWrite(): Boolean {
        // U02: флаг ставится на самой форме, пока асинхронный uiState ещё не успел обновиться.
        var claimed = false
        form.update {
            claimed = !it.saving
            if (claimed) it.copy(saving = true) else it
        }
        return claimed
    }

    /**
     * R5.3: удаление физическое и немедленное (I-22), но экран не закрывается сразу — снекбар
     * «Операция удалена — Отменить» держит копию [UNDO_WINDOW_MS] на случай отмены. Уход с
     * экрана раньше (назад/системная кнопка) отменяет корутину вместе с ViewModel — отмена
     * тогда уже невозможна, удаление подтверждено.
     */
    fun deleteEditing() {
        val id = editingTxnId ?: return
        launchWrite(onError = { uiMessage(R.string.txn_entry_error_delete) }) {
            val existing = txns.getById(id) ?: return@launchWrite
            txns.deleteById(id)
            _pendingUndo.value = existing
            undoJob?.cancel()
            undoJob = viewModelScope.launch {
                delay(UNDO_WINDOW_MS)
                _pendingUndo.value = null
                _finished.value = true
            }
        }
    }

    /** Отмена удаления — та же операция, тот же `id`/`createdAt`/`import_hash` (критерий приёмки). */
    fun undoDelete() {
        val txn = _pendingUndo.value ?: return
        undoJob?.cancel()
        _pendingUndo.value = null
        launchWrite(
            onError = { uiMessage(R.string.txn_entry_error_restore) },
            onSuccess = { _finished.value = true },
        ) {
            txns.restore(txn)
        }
    }

    companion object {
        /** R5.3: 5 секунд на «Отменить» (ROADMAP.md §7, R5.3). */
        const val UNDO_WINDOW_MS = 5_000L

        fun factory(
            txns: TxnRepository,
            accounts: AccountRepository,
            categories: CategoryRepository,
            currencies: CurrencyRepository,
            editingTxnId: String? = null,
            initialKind: EntryKind = EntryKind.EXPENSE,
            initialCategoryId: String? = null,
            initialAccountId: String? = null,
            repeatTxnId: String? = null,
            pinnedEntries: PinnedEntries = InMemoryPinnedEntries(),
            favouriteCategories: FavouriteCategories = InMemoryFavouriteCategories(),
            lastAccount: LastAccountStore = LastAccountStore.None,
            categoryUndo: CategoryEditUndoViewModel? = null,
            savedStateHandle: SavedStateHandle? = null,
        ) = viewModelFactory {
            initializer {
                // R5.4: createSavedStateHandle() — расширение на CreationExtras, доступное здесь
                // потому что NavBackStackEntry/ComponentActivity, из которых viewModel(...) берёт
                // extras, сами являются SavedStateRegistryOwner (navigation-compose 2.9.0).
                TxnEntryViewModel(
                    txns, accounts, categories, currencies, editingTxnId, initialKind,
                    initialCategoryId = initialCategoryId, initialAccountId = initialAccountId,
                    repeatTxnId = repeatTxnId,
                    savedStateHandle = savedStateHandle ?: createSavedStateHandle(),
                    pinnedEntries = pinnedEntries,
                    favouriteCategories = favouriteCategories,
                    lastAccount = lastAccount,
                    categoryUndo = categoryUndo,
                )
            }
        }
    }
}
