package net.af0.where

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(application = TestWhereApplication::class, sdk = [33], qualifiers = "w411dp-h891dp")
class FriendsSheetPrivacyPolicyTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private fun tapPrivacyPolicy(openUri: (String) -> Unit) {
        val handler =
            object : UriHandler {
                override fun openUri(uri: String) = openUri(uri)
            }
        composeTestRule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                FriendsSheet(
                    friends = emptyList(),
                    pendingInvites = emptyList(),
                    displayName = "",
                    onDisplayNameChange = {},
                    pausedFriendIds = emptySet(),
                    friendLastPing = emptyMap(),
                    onTogglePause = {},
                    onCreateInvite = {},
                    onCancelInvite = {},
                    onScanQr = {},
                    onRename = { _, _ -> },
                    onRemove = {},
                    onDismiss = {},
                )
            }
        }
        // Not performClick(): Robolectric doesn't deliver touches to the bottom sheet's own window.
        composeTestRule.onNodeWithText("Privacy Policy").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
    }

    @Test
    fun opensThePolicy() {
        val opened = mutableListOf<String>()
        tapPrivacyPolicy { opened += it }
        assertEquals(listOf("https://where.af0.net/privacy"), opened)
    }

    @Test
    fun showsTheInstalledVersion() {
        tapPrivacyPolicy {}
        composeTestRule.onNodeWithText("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})").assertIsDisplayed()
    }

    @Test
    fun noBrowserDoesNotCrash() {
        var attempts = 0
        tapPrivacyPolicy {
            attempts++
            throw IllegalArgumentException("Can't open $it.")
        }
        assertEquals(1, attempts)
    }
}
