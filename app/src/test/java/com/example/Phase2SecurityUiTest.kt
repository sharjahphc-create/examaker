package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.core.model.ClientError
import com.example.ui.components.ErrorBannerCard
import com.example.ui.theme.ExamMakerTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase2SecurityUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `ErrorBannerCard displays Rescan QR button when isTlsRescanRequired is true`() {
        var rescanClicked = false
        composeRule.setContent {
            ExamMakerTheme {
                ErrorBannerCard(
                    error = ClientError(
                        title = "Server certificate changed",
                        message = "Re-scan the updated QR code from your teacher's screen.",
                        nextStep = "Scan updated QR code",
                        supportCode = "ERR-TLS-02",
                        isTlsRescanRequired = true,
                    ),
                    onDismiss = {},
                    onRescanQr = { rescanClicked = true },
                )
            }
        }

        composeRule.onNodeWithTag("error_rescan_qr_button").assertIsDisplayed().performClick()
        assertTrue(rescanClicked)
    }
}
