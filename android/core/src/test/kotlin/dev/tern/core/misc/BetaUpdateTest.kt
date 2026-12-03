package dev.tern.core.misc

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BetaUpdateTest {
    private fun asset(tag: String, name: String) =
        """{"name": "$name", "browser_download_url": "$RELEASE_DOWNLOADS$tag/$name"}"""

    @Test
    fun versionsFromAssetNames() {
        assertEquals("0.1.5", betaApkVersion("Tern-Beta_0.1.5.apk"))
        assertEquals("0.2.0-beta4", betaApkVersion("Tern-Beta_0.2.0-beta4_android-arm64.apk"))
        assertNull(betaApkVersion("Tern_0.1.29_android-arm64.apk"))
        assertNull(betaApkVersion("Tern-Beta_.apk"))
        assertNull(betaApkVersion("latest.json"))
    }

    @Test
    fun newestBetaAcrossReleases() {
        val json = Json.parseToJsonElement(
            """[
              {"draft": true, "assets": [${asset("beta-v9", "Tern-Beta_9.0.0.apk")}]},
              {"draft": false, "prerelease": false, "assets": [${asset("android-v0.1.29", "Tern_0.1.29_android-arm64.apk")}]},
              {"draft": false, "prerelease": true, "body": " Beta fixes ", "published_at": "2026-12-04T10:00:00Z",
               "assets": [${asset("beta-v0.1.0-beta5", "Tern-Beta_0.1.0-beta5.apk")}]},
              {"draft": false, "prerelease": true, "assets": [${asset("beta-v0.1.0-beta4", "Tern-Beta_0.1.0-beta4.apk")}]},
              {"draft": false, "assets": [{"name": "Tern-Beta_8.0.0.apk", "browser_download_url": "https://example.test/Tern-Beta_8.0.0.apk"}]}
            ]""",
        )
        val r = newestBetaApk(json)!!
        assertEquals("0.1.0-beta5", r.version)
        assertEquals("Beta fixes", r.notes)
        assertEquals("${RELEASE_DOWNLOADS}beta-v0.1.0-beta5/Tern-Beta_0.1.0-beta5.apk", r.apk)
        assertNull(newestBetaApk(Json.parseToJsonElement("[]")))
        // Only Tauri and desktop releases: no update channel.
        assertNull(newestBetaApk(Json.parseToJsonElement("""[{"assets": [${asset("v0.1.29", "Tern_0.1.29_android-arm64.apk")}]}]""")))
    }

    @Test
    fun comparesVersions() {
        assertTrue(newerVersion("0.1.10", "0.1.9"))
        assertTrue(newerVersion("0.1.0-beta5", "0.1.0-beta4"))
        assertTrue(newerVersion("0.1.0", "0.1.0-beta4"))
        assertTrue(newerVersion("v1.0.0", "0.9.9"))
        assertFalse(newerVersion("0.1.0-beta4", "0.1.0-beta4"))
        assertFalse(newerVersion("0.1.0-beta4", "0.1.0"))
    }
}
