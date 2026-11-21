package com.corriente.app.ui.txnentry

import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.corriente.app.CorrienteApplication
import com.corriente.app.MainActivity
import com.corriente.app.R
import com.corriente.app.clearMutableTables
import com.corriente.app.navigation.NavLayout
import com.corriente.app.navigation.navLayoutFor
import com.corriente.app.ui.common.formatDayHeader
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * R5.1: сценарий целиком — FAB «Записать расход» → выбор категории → ввод суммы по клавиатуре
 * → «Сохранить» → строка появляется в списке операций. Падает, если сломается маршрутизация
 * FAB на [com.corriente.app.navigation.CorrienteNavHost], сборка суммы в [AmountInput], или
 * запись через `TxnRepository.addExpense`.
 *
 * [БД]: держит настоящую Activity/БД устройства (ручной DI-контейнер — ADR-011, подменить
 * репозитории тестовыми нечем), поэтому требует подключённого устройства/эмулятора.
 */
@RunWith(AndroidJUnit4::class)
class TxnEntryFlowInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun seed() {
        val container = (composeRule.activity.applicationContext as CorrienteApplication).container
        runBlocking {
            container.database.clearMutableTables()
            container.database.accountDao().insert(
                AccountEntity(
                    id = "ui-test-cash", name = "Наличные-тест", currencyCode = "RUB",
                    kind = AccountKind.CASH, color = 0,
                ),
            )
            container.database.categoryDao().insert(
                CategoryEntity(id = "ui-test-food", name = "Еда-тест", kind = CategoryKind.EXPENSE, color = 0),
            )
        }
        composeRule.waitForIdle()
    }

    @Test
    fun enteringAnExpenseThroughTheFabSavesItAndItAppearsInTheList() {
        val expenseCd = composeRule.activity.getString(R.string.txn_add_expense)
        composeRule.onNodeWithContentDescription(expenseCd).performClick()

        // Экран ввода: сумма 12.50, затем поле категории → «Еда-тест». Сумма уже набрана, поэтому тап по категории
        // сразу записывает операцию (как «Добавить расход») и форма закрывается.
        composeRule.onNodeWithText("1").performClick()
        composeRule.onNodeWithText("2").performClick()
        composeRule.onNodeWithText(".").performClick()
        composeRule.onNodeWithText("5").performClick()
        composeRule.onNodeWithText("0").performClick()

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.txn_entry_no_category)).performClick()
        composeRule.onNodeWithText("Еда-тест").performClick()
        composeRule.waitForIdle()

        // Назад в списке операций — строка с категорией и суммой должна быть в списке. Сверху теперь шапка с
        // кольцом, строка может оказаться ниже экрана (LazyColumn её не рисует) — сначала прокручиваем к ней.
        // На медленном эмуляторе возврат с экрана ввода может ещё анимироваться — ждём, пока список появится.
        composeRule.waitUntil(timeoutMillis = 10_000) { composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size == 1 }
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Еда-тест"))
        composeRule.onNodeWithText("Еда-тест").assertExists()
        // MoneyFormatter (I-25): знак «-», точка десятичная, независимо от локали устройства.
        // Сумма встречается и в строке операции, и в подытоге дня (единственный расход за день) —
        // поэтому onAllNodesWithText + первый, а не onNodeWithText (тот требует ровно один узел).
        composeRule.onAllNodesWithText("-12.50\u00A0₽").onFirst().assertExists()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.undo)).performClick()
        composeRule.waitUntil(10_000) {
            !runBlocking { container().database.txnDao().observeAnyExist().first() }
        }
    }

    @Test
    fun quickCategoryEditCanBeUndoneAfterTheFormCloses() {
        val activity = composeRule.activity
        val twoPane = navLayoutFor(activity.resources.configuration.screenWidthDp) == NavLayout.RAIL_TWO_PANE
        val emptyPane = activity.getString(R.string.txn_pane_empty_title)
        if (twoPane) composeRule.onNodeWithText(emptyPane).assertExists()
        val container = container()
        val original = runBlocking {
            container.database.categoryDao().insert(
                CategoryEntity(id = "ui-test-taxi", name = "Такси-тест", kind = CategoryKind.EXPENSE, color = 0),
            )
            container.txnRepository.addExpense(
                "ui-test-cash", Money(Minor(1250), CurrencyCode("RUB")), "ui-test-food", LocalDate.now(), "Обед-тест",
            )
        }
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size == 1 }
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Обед-тест"))
        composeRule.onNodeWithText("Обед-тест").performClick()
        val category = activity.getString(R.string.txn_entry_category)
        composeRule.onNodeWithContentDescription("$category: Еда-тест").performClick()
        composeRule.onNodeWithText("Такси-тест").performClick()

        val message = activity.getString(R.string.txn_category_saved_message)
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        if (twoPane) composeRule.onNodeWithText(emptyPane).assertExists()
        composeRule.onNodeWithText(activity.getString(R.string.undo)).performClick()
        composeRule.waitUntil(10_000) {
            runBlocking { container.database.txnDao().getById(original.id)?.categoryId } == "ui-test-food"
        }
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Обед-тест"))
        composeRule.onAllNodesWithText("Еда-тест").onFirst().assertExists()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun yesterdayClosesTheCalendarAndLeavesTheAmountReadyToSave() {
        val activity = composeRule.activity
        val dateButton = activity.getString(R.string.txn_entry_date)
        val yesterdayLabel = activity.getString(R.string.date_yesterday)
        val todayLabel = activity.getString(R.string.date_today)
        composeRule.onNodeWithContentDescription(activity.getString(R.string.txn_add_expense)).performClick()
        composeRule.onNodeWithText("4").performClick()
        composeRule.onNodeWithText("2").performClick()

        composeRule.onNodeWithContentDescription(dateButton).performClick()
        composeRule.onNode(hasText(yesterdayLabel) and hasAnyAncestor(isDialog())).performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        composeRule.onNodeWithText(yesterdayLabel).assertExists()
        composeRule.onNodeWithText("42").assertExists()
        org.junit.Assert.assertFalse(runBlocking { container().database.txnDao().observeAnyExist().first() })

        // После «Вчера» календарь открывается в месяце выбранной даты. Обычный выбор остаётся доступным.
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val otherDate = yesterday.withDayOfMonth(if (yesterday.dayOfMonth == 15) 16 else 15)
        composeRule.onNodeWithContentDescription(dateButton).performClick()
        val locale = activity.resources.configuration.locales[0]
        val description = checkNotNull(DatePickerDefaults.dateFormatter().formatDate(
            otherDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), locale, forContentDescription = true,
        ))
        composeRule.onNode(hasText(description, substring = true) and hasAnyAncestor(isDialog())).performClick()
        composeRule.onNode(hasText(activity.getString(R.string.save)) and hasAnyAncestor(isDialog())).performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        val dateLabel = formatDayHeader(otherDate, today, locale, todayLabel, yesterdayLabel)
        composeRule.onNodeWithText(dateLabel).assertExists()
        composeRule.onNodeWithText("42").assertExists()
        composeRule.onNodeWithText(activity.getString(R.string.txn_entry_add_expense)).performClick()
        composeRule.waitUntil(10_000) {
            runBlocking {
                container().database.txnDao().observeAll().first().singleOrNull()?.let {
                    it.date == otherDate.toString() && it.amountMinor == 4200L
                } ?: false
            }
        }
    }

    @Test
    fun swipingBetweenKeypadAndCategoriesKeepsTheAmountAndRestoresTheKeys() {
        val activity = composeRule.activity
        composeRule.onNodeWithContentDescription(activity.getString(R.string.txn_add_expense)).performClick()
        for (digit in "12345") composeRule.onNodeWithText(digit.toString()).performClick()

        composeRule.onNodeWithText("4").performTouchInput {
            swipe(center, center - Offset(0f, height * 3f), durationMillis = 320)
        }
        composeRule.onNodeWithText("Еда-тест").assertIsDisplayed()
        composeRule.onNodeWithText("12345").assertIsDisplayed()

        composeRule.onNodeWithTag("txn-entry-category-handle").performTouchInput {
            swipe(center, center + Offset(0f, height * 12f), durationMillis = 320)
        }
        composeRule.onNodeWithText("4").assertIsDisplayed()
        composeRule.onNodeWithText("12345").assertIsDisplayed()
        org.junit.Assert.assertFalse(runBlocking { container().database.txnDao().observeAnyExist().first() })
    }

    private fun container() = (composeRule.activity.applicationContext as CorrienteApplication).container

    // U06: изменённая форма не теряется молча — «Назад» спрашивает; «Продолжить ввод» оставляет введённое,
    // «Сбросить» уходит без записи.
    @Test
    fun backOnADirtyFormAsksAndDiscardWritesNothing() {
        val activity = composeRule.activity
        composeRule.onNodeWithContentDescription(activity.getString(R.string.txn_add_expense)).performClick()
        composeRule.onNodeWithText("4").performClick()
        composeRule.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()

        composeRule.onNodeWithText(activity.getString(R.string.txn_entry_discard_title)).assertExists()
        composeRule.onNodeWithText(activity.getString(R.string.txn_entry_continue)).performClick()
        composeRule.onNodeWithText(activity.getString(R.string.txn_entry_add_expense)).assertExists()

        composeRule.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()
        composeRule.onNodeWithText(activity.getString(R.string.txn_entry_discard_confirm)).performClick()
        // Экран ввода закрыт (на пустом списке есть своя кнопка «Добавить расход» — проверяем по заголовку).
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(activity.getString(R.string.txn_entry_title)).fetchSemanticsNodes().isEmpty()
        }
        val anyTxn = runBlocking {
            (activity.applicationContext as CorrienteApplication).container.database.txnDao().observeAnyExist().first()
        }
        org.junit.Assert.assertFalse(anyTxn)
    }
}
