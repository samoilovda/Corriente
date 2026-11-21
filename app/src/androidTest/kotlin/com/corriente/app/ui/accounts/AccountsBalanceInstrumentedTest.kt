package com.corriente.app.ui.accounts

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.corriente.app.CorrienteApplication
import com.corriente.app.MainActivity
import com.corriente.app.R
import com.corriente.app.clearMutableTables
import com.corriente.data.db.entity.AccountEntity
import com.corriente.data.db.entity.AccountKind
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import com.corriente.money.MoneyFormatter
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate

class AccountsBalanceInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun accountRowAndAdjustmentShowTodaysBalanceAlongsideFutureEntries() {
        val activity = composeRule.activity
        val container = (activity.applicationContext as CorrienteApplication).container
        val uzs = CurrencyCode("UZS")
        val accountName = "Счёт в сумах"
        val currency = runBlocking {
            container.database.clearMutableTables()
            container.database.accountDao().insert(
                AccountEntity("accounts-cash", accountName, "UZS", AccountKind.CASH, 800_000_00, 0),
            )
            container.txnRepository.addExpense(
                "accounts-cash", Money(Minor(100_000_00), uzs), null, LocalDate.now().plusDays(1),
            )
            checkNotNull(container.currencyRepository.getByCode(uzs))
        }
        val today = MoneyFormatter.format(Money(Minor(800_000_00), uzs), currency)
        val projection = MoneyFormatter.format(Money(Minor(700_000_00), uzs), currency)
        val caption = activity.getString(R.string.accounts_projected_balance, projection)

        composeRule.onNodeWithText(activity.getString(R.string.nav_accounts)).performClick()
        val row = hasClickAction() and hasText(accountName)
        composeRule.waitUntil(10_000) { composeRule.onAllNodes(row and hasText(caption)).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNode(row and hasText(today) and hasText(caption)).assertExists()
        composeRule.onNode(row).performTouchInput { longClick() }

        composeRule.onNodeWithText(activity.getString(R.string.adjust_body, accountName, today)).assertExists()
        composeRule.onNodeWithText(activity.getString(R.string.adjust_no_difference)).assertExists()
    }
}
