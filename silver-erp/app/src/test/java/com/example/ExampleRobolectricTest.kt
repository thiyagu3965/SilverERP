package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.PureWeightCalculator
import com.example.data.model.StatementCalculator
import com.example.data.model.Transaction
import com.example.data.model.TransactionType
import com.example.ui.localization.AppLanguage
import com.example.ui.localization.EnglishStrings
import com.example.ui.localization.TamilStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Silver ERP", appName)
  }

  @Test
  fun `test pure weight calculation formula`() {
    // Spec Example: 6369 weight @ 76.00 touch = 4840.4 pure weight
    val pure1 = PureWeightCalculator.calculate(6369.0, 76.00, 0.0)
    assertEquals(4840.4, pure1, 0.1)

    // Spec Example: 3616 weight @ 67.02 touch = 2423.4 pure weight
    val pure2 = PureWeightCalculator.calculate(3616.0, 67.02, 0.0)
    assertEquals(2423.4, pure2, 0.1)

    // Spec Example: 1415 weight @ 65.59 touch = 928.1 pure weight
    val pure3 = PureWeightCalculator.calculate(1415.0, 65.59, 0.0)
    assertEquals(928.1, pure3, 0.1)
  }

  @Test
  fun `test statement running balance calculation`() {
    val txs = listOf(
      Transaction(
        id = 3,
        date = "2026-07-25",
        shopId = 1,
        shopName = "Shop A",
        type = TransactionType.RETURN_KACHA.label,
        weight = 5000.0,
        touch = 70.0,
        pureWeight = 3500.0,
        createdAt = 300L
      ),
      Transaction(
        id = 1,
        date = "2026-07-23",
        shopId = 1,
        shopName = "Shop A",
        type = TransactionType.DELIVERY.label,
        weight = 6369.0,
        touch = 65.0,
        touchAdjustment = 11.0,
        pureWeight = 4840.4,
        createdAt = 100L
      ),
      Transaction(
        id = 2,
        date = "2026-07-23",
        shopId = 1,
        shopName = "Shop A",
        type = TransactionType.RETURN_KACHA.label,
        weight = 3616.0,
        touch = 67.02,
        pureWeight = 2423.4,
        createdAt = 200L
      )
    )

    val rows = StatementCalculator.buildStatementRows(txs)
    assertEquals(3, rows.size)
    assertEquals(4840.4, rows[0].runningBalance, 0.01)
    assertEquals(2417.0, rows[1].runningBalance, 0.01)
    assertEquals(-1083.0, rows[2].runningBalance, 0.01)

    val textReport = StatementCalculator.formatReportText("Shop A", rows, 4840.4, 5923.4, -1083.0)
    assertTrue(textReport.contains("Balance(g)"))
    assertTrue(textReport.contains("-1083.0"))
  }

  @Test
  fun `test tamil language localization and report formatting`() {
    assertEquals(AppLanguage.ENGLISH, AppLanguage.fromCode(null))
    assertEquals(AppLanguage.ENGLISH, AppLanguage.fromCode("en"))
    assertEquals(AppLanguage.TAMIL, AppLanguage.fromCode("ta"))

    assertEquals("Delivery", EnglishStrings.transactionTypeDisplay(TransactionType.DELIVERY.label))
    assertEquals("Return Kacha", EnglishStrings.transactionTypeDisplay(TransactionType.RETURN_KACHA.label))
    assertEquals("கொடுத்தல்", TamilStrings.transactionTypeDisplay(TransactionType.DELIVERY.label))
    assertEquals("வரவு", TamilStrings.transactionTypeDisplay(TransactionType.RETURN_KACHA.label))
    assertEquals("கடை இருப்பு", TamilStrings.colBalanceShort)

    val rows = StatementCalculator.buildStatementRows(
      listOf(
        Transaction(
          id = 1,
          date = "2026-07-23",
          shopId = 1,
          shopName = "ராஜா ஜூவல்லர்ஸ்",
          type = TransactionType.DELIVERY.label,
          weight = 1000.0,
          touch = 65.0,
          pureWeight = 650.0,
          createdAt = 100L
        )
      )
    )
    val tamilReport = StatementCalculator.formatReportText(
      shopName = TamilStrings.allShops,
      rows = rows,
      totalDelivery = 650.0,
      totalReturn = 0.0,
      currentHold = 650.0,
      strings = TamilStrings
    )
    assertTrue(tamilReport.contains("அனைத்து கடைகள்"))
    assertTrue(tamilReport.contains("கொடுத்தல்"))
    assertTrue(tamilReport.contains("Balance(g)"))
  }
}
