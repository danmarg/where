package net.af0.where

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = TestWhereApplication::class, sdk = [33], qualifiers = "w411dp-h891dp")
class LicensesTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    /** What this flavor's release build ships, from build.gradle.kts. */
    private val releaseModules =
        checkNotNull(System.getProperty("where.releaseModules")) { "Run this through Gradle" }.split(",")

    @Test
    fun everyShippedModuleIsListed() {
        assertTrue(releaseModules.size > 50, "suspiciously few modules: $releaseModules")
        val prefixes = libraries.flatMap { it.modules }
        assertEquals(
            emptyList(),
            releaseModules.filter { module -> prefixes.none(module::startsWith) },
            "add these to Licenses.kt (or the flavor's FlavorLibraries.kt), with their license text",
        )
    }

    @Test
    fun nothingListedIsNoLongerShipped() {
        val prefixes = libraries.flatMap { it.modules }
        assertEquals(emptyList(), prefixes.filter { prefix -> releaseModules.none { it.startsWith(prefix) } })
    }

    @Test
    fun everyLicenseTextIsBundled() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets
        libraries.forEach { library ->
            val text = assets.open("licenses/${library.asset}").bufferedReader().use { it.readText() }
            assertTrue(text.length > 100, library.name)
        }
    }

    @Test
    fun tappingALibraryShowsItsLicense() {
        composeTestRule.setContent { LicensesDialog(onDismiss = {}) }
        composeTestRule.onNodeWithText("Accompanist").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        val licenseText = hasText("TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION", substring = true)
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(licenseText).fetchSemanticsNodes().isNotEmpty() }
        composeTestRule.onNodeWithContentDescription("Back").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.onNodeWithText("Open Source Licenses").assertIsDisplayed()
    }
}
