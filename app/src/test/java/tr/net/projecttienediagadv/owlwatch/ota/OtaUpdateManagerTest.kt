package tr.net.projecttienediagadv.owlwatch.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.ApkArtifact
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.OtaVerificationResult
import tr.net.projecttienediagadv.owlwatch.ota.OtaUpdateManager.RejectionCode
import java.io.ByteArrayInputStream
import java.io.File

class OtaUpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sampleArm64Sha = "a".repeat(64)
    private val sampleUniversalSha = "b".repeat(64)

    private val validGithubReleaseJson = """
        {
          "tag_name": "v0.6.0",
          "assets": [
            {
              "name": "release-manifest.json",
              "browser_download_url": "https://github.com/v1ENIAC/owlwatch/releases/download/v0.6.0/release-manifest.json"
            },
            {
              "name": "app-arm64-v8a-release.apk",
              "browser_download_url": "https://github.com/v1ENIAC/owlwatch/releases/download/v0.6.0/app-arm64-v8a-release.apk"
            },
            {
              "name": "app-universal-release.apk",
              "browser_download_url": "https://objects.githubusercontent.com/owlwatch/app-universal-release.apk"
            }
          ]
        }
    """.trimIndent()

    private val validManifestJson = """
        {
          "appId": "tr.net.projecttienediagadv.owlwatch",
          "versionCode": 6,
          "versionName": "0.6.0",
          "minSdk": 28,
          "releasedAt": "2026-12-06T22:30:00Z",
          "apks": [
            {
              "abi": "arm64-v8a",
              "fileName": "app-arm64-v8a-release.apk",
              "sha256": "$sampleArm64Sha",
              "sizeBytes": 12456789
            },
            {
              "abi": "universal",
              "fileName": "app-universal-release.apk",
              "sha256": "$sampleUniversalSha",
              "sizeBytes": 19456789
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `parseGithubLatestRelease extracts manifest and APK download URLs`() {
        val assets = OtaUpdateManager.parseGithubLatestRelease(validGithubReleaseJson)

        assertEquals("v0.6.0", assets.tagName)
        assertEquals(
            "https://github.com/v1ENIAC/owlwatch/releases/download/v0.6.0/release-manifest.json",
            assets.manifestDownloadUrl
        )
        assertEquals(2, assets.apkDownloadUrls.size)
        assertEquals(
            "https://github.com/v1ENIAC/owlwatch/releases/download/v0.6.0/app-arm64-v8a-release.apk",
            assets.apkDownloadUrls["app-arm64-v8a-release.apk"]
        )
    }

    @Test
    fun `parseGithubLatestRelease rejects missing manifest or disallowed asset hosts`() {
        try {
            OtaUpdateManager.parseGithubLatestRelease("""{"tag_name":"v0.6.0","assets":[]}""")
            fail("Eksik release-manifest.json reddedilmeliydi")
        } catch (_: IllegalArgumentException) {
            // Beklenen
        }

        val evilRelease = validGithubReleaseJson.replace(
            "https://github.com/v1ENIAC/owlwatch/releases/download/v0.6.0/release-manifest.json",
            "https://evil.example.com/release-manifest.json"
        )
        try {
            OtaUpdateManager.parseGithubLatestRelease(evilRelease)
            fail("İzinli olmayan host reddedilmeliydi")
        } catch (_: SecurityException) {
            // Beklenen
        }
    }

    @Test
    fun `parseManifest parses valid release manifest and selects matching ABI or null when incompatible`() {
        val manifest = OtaUpdateManager.parseManifest(validManifestJson)

        assertEquals("tr.net.projecttienediagadv.owlwatch", manifest.appId)
        assertEquals(6, manifest.versionCode)
        assertEquals("0.6.0", manifest.versionName)
        assertEquals(28, manifest.minSdk)
        assertEquals(2, manifest.apks.size)

        val arm64 = OtaUpdateManager.selectBestApkForAbis(manifest.apks, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("app-arm64-v8a-release.apk", arm64?.fileName)

        val universalFallback = OtaUpdateManager.selectBestApkForAbis(manifest.apks, listOf("x86_64"))
        assertEquals("app-universal-release.apk", universalFallback?.fileName)

        val armOnlyApks = listOf(
            ApkArtifact("arm64-v8a", "app-arm64-v8a-release.apk", sampleArm64Sha, 1024L)
        )
        assertNull(OtaUpdateManager.selectBestApkForAbis(armOnlyApks, listOf("x86_64")))
    }

    @Test
    fun `parseManifest rejects malformed JSON, excessive nesting depth, and path traversal filenames`() {
        try {
            OtaUpdateManager.parseManifest("{not-valid-json")
            fail("Bozuk JSON reddedilmeliydi")
        } catch (_: IllegalArgumentException) {
            // Beklenen
        }

        val deeplyNested = "{\"a\":".repeat(40) + "1" + "}".repeat(40)
        try {
            OtaUpdateManager.parseManifest(deeplyNested)
            fail("maxDepth=32 üzerindeki JSON reddedilmeliydi")
        } catch (_: IllegalArgumentException) {
            // Beklenen
        }

        val traversalManifest = validManifestJson.replace(
            "app-arm64-v8a-release.apk",
            "../../evil.apk"
        )
        try {
            OtaUpdateManager.parseManifest(traversalManifest)
            fail("Path traversal içeren APK dosya adı reddedilmeliydi")
        } catch (_: IllegalArgumentException) {
            // Beklenen
        }
    }

    @Test
    fun `isUpdateAvailable compares versionCode and enforces minSdk`() {
        val manifest = OtaUpdateManager.parseManifest(validManifestJson)

        assertTrue(OtaUpdateManager.isUpdateAvailable(currentVersionCode = 5, manifest = manifest, deviceSdkInt = 34))
        assertFalse(OtaUpdateManager.isUpdateAvailable(currentVersionCode = 6, manifest = manifest, deviceSdkInt = 34))
        assertFalse(OtaUpdateManager.isUpdateAvailable(currentVersionCode = 7, manifest = manifest, deviceSdkInt = 34))
        assertFalse(OtaUpdateManager.isUpdateAvailable(currentVersionCode = 1, manifest = manifest, deviceSdkInt = 27))
    }

    @Test
    fun `streamAndVerifySha256 accepts matching digest and deletes file on mismatch`() {
        val cacheDir = tempFolder.newFolder("cache")
        val targetFile = OtaUpdateManager.resolveSafeOtaFile(cacheDir)
        val payload = "simulated-signed-apk-binary-payload-v0.6.0".toByteArray(Charsets.UTF_8)
        val expectedHash = OtaUpdateManager.sha256Hex(payload)

        val okResult = OtaUpdateManager.streamAndVerifySha256(
            input = ByteArrayInputStream(payload),
            targetFile = targetFile,
            expectedSha256Hex = expectedHash
        )
        assertTrue(okResult is OtaVerificationResult.Verified)
        assertTrue(targetFile.exists())
        assertEquals(expectedHash, (okResult as OtaVerificationResult.Verified).sha256Hex)

        val wrongHash = "f".repeat(64)
        val mismatchResult = OtaUpdateManager.streamAndVerifySha256(
            input = ByteArrayInputStream(payload),
            targetFile = targetFile,
            expectedSha256Hex = wrongHash
        )
        assertTrue(mismatchResult is OtaVerificationResult.Rejected)
        assertEquals(RejectionCode.SHA256_MISMATCH, (mismatchResult as OtaVerificationResult.Rejected).code)
        assertFalse("SHA-256 uyuşmazlığında indirilen APK derhal silinmelidir", targetFile.exists())
    }

    @Test
    fun `verifyArchiveMetadataAndSignatures rejects mismatched certificate fingerprint and deletes APK`() {
        val cacheDir = tempFolder.newFolder("cache-sig")
        val apkFile = OtaUpdateManager.resolveSafeOtaFile(cacheDir)
        apkFile.writeText("fake-apk-bytes")
        assertTrue(apkFile.exists())

        val trustedFingerprint = "11".repeat(32)
        val attackerFingerprint = "22".repeat(32)

        assertTrue(
            OtaUpdateManager.verifySigningFingerprints(
                setOf(trustedFingerprint),
                setOf(trustedFingerprint.uppercase())
            )
        )
        assertFalse(
            OtaUpdateManager.verifySigningFingerprints(
                setOf(trustedFingerprint),
                setOf(attackerFingerprint)
            )
        )

        val rejected = OtaUpdateManager.verifyArchiveMetadataAndSignatures(
            apkFile = apkFile,
            archivePackageName = "tr.net.projecttienediagadv.owlwatch",
            expectedPackageName = "tr.net.projecttienediagadv.owlwatch",
            archiveVersionCode = 6L,
            installedVersionCode = 5L,
            expectedVersionCode = 6L,
            archiveSigningFingerprints = setOf(attackerFingerprint),
            installedSigningFingerprints = setOf(trustedFingerprint)
        )

        assertTrue(rejected is OtaVerificationResult.Rejected)
        assertEquals(RejectionCode.SIGNATURE_MISMATCH, (rejected as OtaVerificationResult.Rejected).code)
        assertFalse("İmza parmak izi uyuşmazlığında APK dosyası derhal silinmelidir", apkFile.exists())
    }

    @Test
    fun `requireHttpsUrl and constructor enforce HTTPS and GitHub host allowlist`() {
        val api = OtaUpdateManager.requireHttpsUrl("https://api.github.com/repos/v1ENIAC/owlwatch/releases/latest")
        assertEquals("api.github.com", api.host)
        val cdn = OtaUpdateManager.requireHttpsUrl("https://release-assets.githubusercontent.com/owlwatch.apk")
        assertEquals("release-assets.githubusercontent.com", cdn.host)

        val blockedUrls = listOf(
            "http://api.github.com/repos/v1ENIAC/owlwatch/releases/latest",
            "https://evil.example.com/releases/latest",
            "file:///data/local/tmp/evil.apk",
            "ftp://github.com/owlwatch.apk",
            "",
            "   "
        )
        for (badUrl in blockedUrls) {
            try {
                OtaUpdateManager.requireHttpsUrl(badUrl)
                fail("Güvensiz veya izinli olmayan URL reddedilmeliydi: $badUrl")
            } catch (_: SecurityException) {
                // Beklenen
            }
        }

        try {
            OtaUpdateManager(releasesLatestUrl = "http://api.github.com/repos/v1ENIAC/owlwatch/releases/latest")
            fail("OtaUpdateManager kurucusu HTTP URL'yi reddetmeliydi")
        } catch (_: SecurityException) {
            // Beklenen
        }
    }

    @Test
    fun `resolveSafeOtaFile blocks path traversal attempts`() {
        val cacheDir = tempFolder.newFolder("cache-path")
        val safe = OtaUpdateManager.resolveSafeOtaFile(cacheDir)
        assertEquals(File(File(cacheDir, "ota"), "owlwatch-update.apk").canonicalPath, safe.canonicalPath)

        try {
            OtaUpdateManager.resolveSafeOtaFile(cacheDir, "../escape.apk")
            fail("Path traversal reddedilmeliydi")
        } catch (_: SecurityException) {
            // Beklenen
        }
    }
}
