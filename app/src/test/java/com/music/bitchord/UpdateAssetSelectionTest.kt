package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateAssetSelectionTest {

    private val release = Json.parseToJsonElement(
        """
        {"assets":[
          {"name":"BitChord-v1.9.1.apk","browser_download_url":"https://x/universal","state":"uploaded","digest":"sha256:${"a".repeat(64)}","size":100},
          {"name":"BitChord-v1.9.1_arm64-v8a.apk","browser_download_url":"https://x/arm64","state":"uploaded","digest":"sha256:${"b".repeat(64)}","size":70},
          {"name":"BitChord-v1.9.1_armeabi-v7a.apk","browser_download_url":"https://x/arm","state":"uploaded","digest":"sha256:${"c".repeat(64)}","size":60},
          {"name":"BitChordTV-v1.9.1.apk","browser_download_url":"https://x/tv","state":"uploaded","digest":"sha256:${"d".repeat(64)}","size":90}
        ]}
        """.trimIndent(),
    ).jsonObject

    @Test
    fun `the device ABI split wins over the universal APK`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a", "armeabi-v7a"), "BitChord-")
        assertEquals("BitChord-v1.9.1_arm64-v8a.apk", asset?.name)
        assertEquals("https://x/arm64", asset?.url)
        assertEquals("b".repeat(64), asset?.sha256)
        assertEquals(70L, asset?.size)
    }

    @Test
    fun `the universal APK is the fallback when no ABI matches`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("x86_64"), "BitChord-")
        assertEquals("BitChord-v1.9.1.apk", asset?.name)
    }

    @Test
    fun `the TV APK is never selected by the phone prefix`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a"), "BitChord-")
        assertEquals("BitChord-v1.9.1_arm64-v8a.apk", asset?.name)
        assertNull(AppUpdateChecker.selectUpdateApk(release, emptyList(), "NoSuchPrefix-"))
    }

    @Test
    fun `a different or unreadable package is refused, never thrown`() {
        assertEquals(true, AppUpdateChecker.isExpectedPackage("com.music.bitchord", "com.music.bitchord"))
        // A dev build offered the release APK.
        assertEquals(false, AppUpdateChecker.isExpectedPackage("com.music.bitchord", "com.dev.bitchord"))
        assertEquals(false, AppUpdateChecker.isExpectedPackage(null, "com.music.bitchord"))
    }

    @Test
    fun `rinrin version tags normalize and skip non-version tags like latest`() {
        assertEquals("1.10.1-rinrin.2", AppUpdateChecker.normalizeTagVersion("v1.10.1-rinrin.2"))
        assertEquals("1.10.1-rinrin.2", AppUpdateChecker.normalizeTagVersion("rinrin-v1.10.1-rinrin.2"))
        assertEquals("1.10.2-rinrin.1", AppUpdateChecker.normalizeTagVersion("android-v1.10.2-rinrin.1"))
        assertNull(AppUpdateChecker.normalizeTagVersion("latest"))
    }

    @Test
    fun `rinrin version comparison orders revisions, upstream bumps, and prereleases accurately`() {
        assertTrue(AppUpdateChecker.isNewer("1.10.1-rinrin.2", "1.10.1-rinrin.1"))
        assertTrue(AppUpdateChecker.isNewer("1.10.1-rinrin.10", "1.10.1-rinrin.2"))
        assertTrue(AppUpdateChecker.isNewer("1.10.2-rinrin.1", "1.10.1-rinrin.9"))
        assertTrue(AppUpdateChecker.isNewer("1.10.1-rinrin.1", "1.10.1"))
        assertTrue(AppUpdateChecker.isNewer("1.10.1", "1.10.1-beta2"))
        assertTrue(AppUpdateChecker.isNewer("1.10.1-rinrin.1", "1.10.1-beta2"))
        assertTrue(AppUpdateChecker.isNewer("1.10.1-beta3", "1.10.1-beta2"))

        assertFalse(AppUpdateChecker.isNewer("1.10.1-rinrin.1", "1.10.1-rinrin.1"))
        assertFalse(AppUpdateChecker.isNewer("1.10.1-rinrin.1", "1.10.1-rinrin.2"))
        assertFalse(AppUpdateChecker.isNewer("1.10.1", "1.10.1-rinrin.1"))
        assertFalse(AppUpdateChecker.isNewer("1.10.1-beta2", "1.10.1-rinrin.1"))
    }

    @Test
    fun `selectLatestRelease ignores iOS latest IPA and draft releases and picks newest rinrin APK`() {
        val releases = Json.parseToJsonElement(
            """
            [
              {
                "tag_name": "latest",
                "draft": false,
                "html_url": "https://github.com/rinrin-tkg3/bitchord-carplay/releases/tag/latest",
                "body": "iOS CarPlay IPA",
                "assets": [
                  {"name": "BitChordCarPlay.ipa", "browser_download_url": "https://x/ios.ipa", "state": "uploaded", "size": 500}
                ]
              },
              {
                "tag_name": "v1.10.1-rinrin.3",
                "draft": true,
                "html_url": "https://github.com/rinrin-tkg3/bitchord-carplay/releases/tag/v1.10.1-rinrin.3",
                "body": "Draft build",
                "assets": [
                  {"name": "BitChord-rinrin-v1.10.1-rinrin.3.apk", "browser_download_url": "https://x/draft.apk", "state": "uploaded", "size": 200}
                ]
              },
              {
                "tag_name": "v1.10.1-rinrin.2",
                "draft": false,
                "html_url": "https://github.com/rinrin-tkg3/bitchord-carplay/releases/tag/v1.10.1-rinrin.2",
                "body": "## Changes\n- Faster Wi-Fi startup",
                "assets": [
                  {"name": "BitChord-rinrin-v1.10.1-rinrin.2.apk", "browser_download_url": "https://x/rinrin2.apk", "state": "uploaded", "digest": "sha256:${"e".repeat(64)}", "size": 12345}
                ]
              },
              {
                "tag_name": "v1.10.1-rinrin.1",
                "draft": false,
                "html_url": "https://github.com/rinrin-tkg3/bitchord-carplay/releases/tag/v1.10.1-rinrin.1",
                "body": "Initial rinrin build",
                "assets": [
                  {"name": "BitChord-rinrin-v1.10.1-rinrin.1.apk", "browser_download_url": "https://x/rinrin1.apk", "state": "uploaded", "size": 12000}
                ]
              }
            ]
            """.trimIndent(),
        ).jsonArray

        val chosen = AppUpdateChecker.selectLatestRelease(
            releases = releases,
            currentVersion = "1.10.1-rinrin.1",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
        )
        assertNotNull(chosen)
        assertEquals("1.10.1-rinrin.2", chosen?.version)
        assertEquals("https://x/rinrin2.apk", chosen?.apkUrl)
        assertEquals("e".repeat(64), chosen?.apkSha256)
        assertEquals(12345L, chosen?.apkSize)

        val upToDate = AppUpdateChecker.selectLatestRelease(
            releases = releases,
            currentVersion = "1.10.1-rinrin.2",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
        )
        assertNull(upToDate)
    }

    @Test
    fun `plain BitChord apk asset is accepted as universal fallback while BitChordTV is ignored`() {
        val plainRelease = Json.parseToJsonElement(
            """
            {"assets":[
              {"name":"BitChordTV.apk","browser_download_url":"https://x/tv","state":"uploaded","size":90},
              {"name":"BitChord.apk","browser_download_url":"https://x/plain","state":"uploaded","size":120}
            ]}
            """.trimIndent(),
        ).jsonObject
        val asset = AppUpdateChecker.selectUpdateApk(plainRelease, listOf("arm64-v8a"), "BitChord-")
        assertEquals("BitChord.apk", asset?.name)
        assertEquals("https://x/plain", asset?.url)
    }
}
