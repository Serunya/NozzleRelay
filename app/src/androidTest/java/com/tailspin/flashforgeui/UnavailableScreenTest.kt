package com.tailspin.flashforgeui

import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tailspin.flashforgeui.auth.AuthProblem
import com.tailspin.flashforgeui.auth.ServerAddress
import com.tailspin.flashforgeui.auth.SessionScreen
import com.tailspin.flashforgeui.ui.theme.FlashForgeUiTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UnavailableScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun networkFailureScreenRendersAndAllowsRetry() {
        var retried = false
        compose.setContent {
            FlashForgeUiTheme {
                UnavailableScreen(
                    screen = SessionScreen.Unavailable(ServerAddress.Default, AuthProblem.NETWORK),
                    onRetry = { retried = true },
                    onChangeServer = {},
                    onSignOut = {},
                    modifier = Modifier,
                )
            }
        }

        val activity = compose.activity
        compose.onNodeWithText(activity.getString(R.string.network_problem)).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.retry)).performClick()
        compose.runOnIdle { assertTrue(retried) }
    }
}
