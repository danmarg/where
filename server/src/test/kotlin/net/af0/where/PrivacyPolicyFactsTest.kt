package net.af0.where

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins what the privacy policy (https://where.af0.net/privacy) says about the server. If a test here
 * fails, update `privacy.html` and its "Last Updated" date in the danmarg/where-site repo, and
 * publish it before deploying the server change; then update the value here.
 */
class PrivacyPolicyFactsTest {
    private val flyToml = File("fly.toml").readText()

    private fun flySetting(name: String): String? =
        Regex("""^\s*$name\s*=\s*['"](.*?)['"]""", RegexOption.MULTILINE).find(flyToml)?.groupValues?.get(1)

    private fun assertPolicySays(
        expected: Any,
        actual: Any?,
        what: String,
    ) = assertEquals(
        expected,
        actual,
        "$what changed: update the privacy policy (privacy.html in danmarg/where-site) before deploying, then this test.",
    )

    @Test
    fun retention() {
        val dayMs = 24 * 60 * 60 * 1000L
        assertPolicySays(90 * dayMs, MAILBOX_TTL_MS, "How long uncollected messages are kept")
        assertPolicySays(7 * dayMs, SHORT_MESSAGE_TTL_MS, "How long uncollected pairing messages are kept")
        assertPolicySays(7 * dayMs, RECEIVED_IDS_TTL_MS, "How long delivery records are kept")
    }

    /** Both are in Frankfurt, Germany. */
    @Test
    fun regions() {
        assertPolicySays("fra", flySetting("primary_region"), "The Fly.io region")
        assertPolicySays("eu-central-1", flySetting("AWS_REGION"), "The DynamoDB region")
    }
}
