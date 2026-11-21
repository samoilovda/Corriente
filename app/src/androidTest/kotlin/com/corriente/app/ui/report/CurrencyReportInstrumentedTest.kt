package com.corriente.app.ui.report

import android.view.KeyEvent
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import com.corriente.app.CorrienteApplication
import com.corriente.app.MainActivity
import com.corriente.app.R
import com.corriente.app.clearMutableTables
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.db.entity.CategoryEntity
import com.corriente.data.db.entity.CategoryKind
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import com.corriente.money.MoneyFormatter
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate

class CurrencyReportInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.applicationContext as CorrienteApplication).container
    private val usd = CurrencyCode("USD")
    private val income = Money(Minor(9100), usd)
    private val date = LocalDate.now().minusMonths(1).withDayOfMonth(1)
    private val salary = "Зарплата-тест"
    private val note = "Выплата-тест"

    @Test
    fun backClosesTransactionsThenRestoresCurrencySummaryAtItsPreviousPosition() {
        seed(withManyExpenses = true)
        val incomeRow = openSummary()
        val period = periodLabel(PeriodMode.MONTH, periodRange(PeriodMode.MONTH, date))
        openIncomeDetails(incomeRow)
        composeRule.onNodeWithText(text(R.string.category_kind_income)).assertIsSelected()
        composeRule.onAllNodesWithText(period).onFirst().assertExists()
        openSalaryTransactions()
        composeRule.onNodeWithText(note).assertExists()

        pressBack()
        composeRule.onNodeWithText(note).assertDoesNotExist()
        composeRule.onNodeWithText(text(R.string.report_tab_categories)).assertIsSelected()
        pressBack()

        composeRule.onNodeWithText(text(R.string.report_tab_currencies)).assertIsSelected()
        composeRule.onNodeWithText(period).assertExists()
        composeRule.onNode(incomeRow).assertIsDisplayed()
    }

    @Test
    fun categoryEditFromReportOffersUndoOnReturn() {
        val id = seed()
        openIncomeDetails(openSummary())
        openSalaryTransactions()
        composeRule.onNodeWithText(note).performClick()
        composeRule.onNodeWithText(salary).performClick()
        composeRule.onNodeWithText(text(R.string.txn_entry_no_category)).performClick()

        val message = text(R.string.txn_category_saved_message)
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText(text(R.string.undo)).performClick()
        composeRule.waitUntil(10_000) {
            runBlocking { container.database.txnDao().getById(id)?.categoryId } == "report-salary"
        }
    }

    private fun seed(withManyExpenses: Boolean = false): String = runBlocking {
        val db = container.database
        db.clearMutableTables()
        db.accountDao().insert(AccountEntity("report-usd", "Доллары-тест", "USD", AccountKind.CASH, color = 0))
        db.categoryDao().insert(CategoryEntity("report-salary", salary, CategoryKind.INCOME, color = 0))
        val id = container.txnRepository.addIncome("report-usd", income, "report-salary", date, note).id
        container.txnRepository.addExpense("report-usd", Money(Minor(2400), usd), null, date)
        if (withManyExpenses) {
            for (code in listOf("AUD", "CAD", "CHF", "CNY", "EUR", "GBP", "JPY", "KRW", "NOK", "NZD", "SEK", "SGD")) {
                val account = "report-$code"
                db.accountDao().insert(AccountEntity(account, code, code, AccountKind.CASH, color = 0))
                container.txnRepository.addExpense(account, Money(Minor(100), CurrencyCode(code)), null, date)
            }
        }
        id
    }

    private fun openSummary(): SemanticsMatcher {
        val currency = runBlocking { checkNotNull(container.currencyRepository.getByCode(usd)) }
        val row = hasClickAction() and hasText("USD") and hasText(MoneyFormatter.format(income, currency))
        composeRule.onNodeWithText(text(R.string.nav_report)).performClick()
        composeRule.onNodeWithContentDescription(text(R.string.report_prev)).performClick()
        composeRule.onNodeWithText(text(R.string.report_tab_currencies)).performClick()
        return row
    }

    private fun openIncomeDetails(row: SemanticsMatcher) {
        composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(row)
        composeRule.onNode(row).performClick()
    }

    private fun openSalaryTransactions() {
        val row = hasClickAction() and hasText(salary)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(row)
        composeRule.onNode(row).performClick()
    }

    private fun text(id: Int) = composeRule.activity.getString(id)

    private fun pressBack() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.waitForIdle()
    }
}
