package tr.net.projecttienediagadv.owlwatch.ota

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * OwlWatch eşleştirmesiz, doğrudan GitHub Releases API tabanlı OTA güncelleme istemcisi.
 *
 * Güvenlik garantileri:
 * 1. Yalnızca HTTPS ve izinli GitHub alan adlarına (`api.github.com`, `github.com`,
 *    `objects.githubusercontent.com`, `release-assets.githubusercontent.com`,
 *    `github-releases.githubusercontent.com`) izin verir; yönlendirmeleri her adımda doğrular.
 * 2. Eşleştirme/token gerektirmez; `If-None-Match` ETag desteğiyle doğrudan
 *    `https://api.github.com/repos/v1ENIAC/owlwatch/releases/latest` uç noktasını sorgular.
 * 3. İndirilen APK'yı yalnızca `cacheDir/ota/owlwatch-update.apk` yoluna (path traversal korumalı) yazar.
 * 4. İndirme sırasında akış (streaming) SHA-256 doğrulaması yapar; uyuşmazsa dosyayı derhal siler.
 * 5. `SigningInfo` / `getPackageArchiveInfo` ile indirilen APK'nın imza sertifikası SHA-256 parmak izini
 *    kurulu uygulamanın kendi imza parmak iziyle birebir doğrular (anti-downgrade dahil); uyuşmazsa siler.
 * 6. Doğrulanan APK'yı dinamik `FileProvider` (`${context.packageName}.fileprovider`) üzerinden yükleyiciye iletir.
 */
class OtaUpdateManager(
    private val releasesLatestUrl: String = DEFAULT_RELEASES_LATEST_URL,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {

    init {
        requireHttpsUrl(releasesLatestUrl)
    }

    data class ApkArtifact(
        val abi: String,
        val fileName: String,
        val sha256: String,
        val sizeBytes: Long
    )

    data class ReleaseManifest(
        val appId: String,
        val versionCode: Int,
        val versionName: String,
        val minSdk: Int,
        val releasedAt: String,
        val apks: List<ApkArtifact>
    )

    data class GithubReleaseAssets(
        val tagName: String,
        val manifestDownloadUrl: String,
        val apkDownloadUrls: Map<String, String>
    )

    sealed class UpdateCheckResult {
        data class NotModified(val etag: String?) : UpdateCheckResult()
        data class UpToDate(val manifest: ReleaseManifest, val etag: String?) : UpdateCheckResult()
        data class UpdateAvailable(
            val manifest: ReleaseManifest,
            val selectedApk: ApkArtifact,
            val downloadUrl: String,
            val etag: String?
        ) : UpdateCheckResult()
    }

    enum class RejectionCode {
        INSECURE_URL,
        PATH_TRAVERSAL,
        SHA256_MISMATCH,
        SIGNATURE_MISMATCH,
        PACKAGE_ID_MISMATCH,
        DOWNGRADE_BLOCKED,
        INVALID_MANIFEST,
        SIZE_LIMIT_EXCEEDED,
        IO_ERROR
    }

    sealed class OtaVerificationResult {
        data class Verified(
            val apkFile: File,
            val sha256Hex: String,
            val signingCertSha256Hex: String
        ) : OtaVerificationResult()

        data class Rejected(
            val code: RejectionCode,
            val reason: String
        ) : OtaVerificationResult()
    }

    /**
     * Doğrudan GitHub Releases API (`/releases/latest`) üzerinden son sürümü ETag desteğiyle denetler.
     */
    fun checkForUpdate(
        currentVersionCode: Int,
        deviceSdkInt: Int = Build.VERSION.SDK_INT,
        supportedAbis: List<String> = Build.SUPPORTED_ABIS.toList(),
        previousEtag: String? = null
    ): UpdateCheckResult {
        requireHttpsUrl(releasesLatestUrl)

        val releaseConn = openSecureGetFollowingRedirects(
            initialUrl = releasesLatestUrl,
            acceptHeader = "application/vnd.github+json",
            etag = previousEtag
        )
        val (releaseBody, responseEtag) = try {
            val status = releaseConn.responseCode
            val etag = releaseConn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
            if (status == HttpsURLConnection.HTTP_NOT_MODIFIED) {
                return UpdateCheckResult.NotModified(etag ?: previousEtag)
            }
            if (status == HttpsURLConnection.HTTP_NOT_FOUND) {
                throw IOException(PRIVATE_REPO_404_MESSAGE)
            }
            if (status == 403 || status == 429) {
                throw IOException("GitHub API istek limiti aşıldı (HTTP $status). Lütfen birkaç dakika sonra tekrar deneyin.")
            }
            if (status !in 200..299) {
                throw IOException("GitHub sürüm kontrolü başarısız: HTTP $status")
            }
            val body = releaseConn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            body to etag
        } finally {
            releaseConn.disconnect()
        }

        val githubAssets = parseGithubLatestRelease(releaseBody)

        val manifestConn = openSecureGetFollowingRedirects(
            initialUrl = githubAssets.manifestDownloadUrl,
            acceptHeader = "application/json",
            etag = null
        )
        val manifestBody = try {
            val status = manifestConn.responseCode
            if (status !in 200..299) {
                throw IOException("release-manifest.json indirilemedi: HTTP $status")
            }
            manifestConn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            manifestConn.disconnect()
        }

        val manifest = parseManifest(manifestBody)
        if (!isUpdateAvailable(currentVersionCode, manifest, deviceSdkInt)) {
            return UpdateCheckResult.UpToDate(manifest, responseEtag)
        }
        val selectedApk = selectBestApkForAbis(manifest.apks, supportedAbis)
            ?: throw IOException("Cihaz ABI'siyle uyumlu APK bulunamadı.")
        val apkDownloadUrl = githubAssets.apkDownloadUrls[selectedApk.fileName]
            ?: throw IOException("GitHub sürümünde '${selectedApk.fileName}' indirme bağlantısı bulunamadı.")

        requireHttpsUrl(apkDownloadUrl)
        return UpdateCheckResult.UpdateAvailable(
            manifest = manifest,
            selectedApk = selectedApk,
            downloadUrl = apkDownloadUrl,
            etag = responseEtag
        )
    }

    /**
     * GitHub Release APK dosyasını `cacheDir/ota/owlwatch-update.apk` yoluna indirir,
     * akış SHA-256 doğrulamasını ve `SigningInfo` sertifika parmak izi doğrulamasını uygular.
     */
    fun downloadAndVerifyApk(
        context: Context,
        downloadUrl: String,
        artifact: ApkArtifact,
        expectedVersionCode: Int,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): OtaVerificationResult {
        runCatching { requireHttpsUrl(downloadUrl) }.onFailure { err ->
            return OtaVerificationResult.Rejected(
                RejectionCode.INSECURE_URL,
                err.message ?: "Geçersiz veya izinli olmayan indirme URL'si"
            )
        }

        val targetFile = runCatching { resolveSafeOtaFile(context.cacheDir) }
            .getOrElse { err ->
                return OtaVerificationResult.Rejected(
                    RejectionCode.PATH_TRAVERSAL,
                    err.message ?: "OTA hedef yolu doğrulanamadı"
                )
            }

        val conn = runCatching {
            openSecureGetFollowingRedirects(
                initialUrl = downloadUrl,
                acceptHeader = "application/octet-stream",
                etag = null
            )
        }.getOrElse { err ->
            return OtaVerificationResult.Rejected(
                if (err is SecurityException) RejectionCode.INSECURE_URL else RejectionCode.IO_ERROR,
                err.message ?: "HTTPS bağlantısı açılamadı"
            )
        }

        val shaResult = try {
            val status = conn.responseCode
            if (status == HttpsURLConnection.HTTP_NOT_FOUND) {
                deleteQuietly(targetFile)
                return OtaVerificationResult.Rejected(RejectionCode.IO_ERROR, PRIVATE_REPO_404_MESSAGE)
            }
            if (status !in 200..299) {
                deleteQuietly(targetFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.IO_ERROR,
                    "APK indirme başarısız: HTTP $status"
                )
            }
            val contentLength = conn.contentLengthLong.takeIf { it > 0 } ?: artifact.sizeBytes
            conn.inputStream.use { input ->
                streamAndVerifySha256(
                    input = input,
                    targetFile = targetFile,
                    expectedSha256Hex = artifact.sha256,
                    maxBytes = MAX_APK_BYTES,
                    expectedTotalBytes = contentLength,
                    onProgress = onProgress
                )
            }
        } catch (err: IOException) {
            deleteQuietly(targetFile)
            return OtaVerificationResult.Rejected(
                RejectionCode.IO_ERROR,
                err.message ?: "APK akış indirme hatası"
            )
        } finally {
            conn.disconnect()
        }

        if (shaResult is OtaVerificationResult.Rejected) {
            deleteQuietly(targetFile)
            return shaResult
        }
        val verifiedSha = (shaResult as OtaVerificationResult.Verified).sha256Hex

        val installedFingerprints = getInstalledSigningFingerprints(context)
        val installedVersionCode = getInstalledVersionCode(context)
        val archiveCheck = verifyDownloadedApkArchive(
            context = context,
            apkFile = targetFile,
            expectedPackageName = context.packageName,
            installedVersionCode = installedVersionCode,
            expectedVersionCode = expectedVersionCode,
            installedSigningFingerprints = installedFingerprints
        )
        return when (archiveCheck) {
            is OtaVerificationResult.Verified -> OtaVerificationResult.Verified(
                apkFile = targetFile,
                sha256Hex = verifiedSha,
                signingCertSha256Hex = archiveCheck.signingCertSha256Hex
            )
            is OtaVerificationResult.Rejected -> {
                deleteQuietly(targetFile)
                archiveCheck
            }
        }
    }

    /**
     * Doğrulanmış APK için dinamik `FileProvider` URI'si üzerinden Android sistem paket yükleyicisini başlatır.
     */
    fun launchSystemInstaller(context: Context, verified: OtaVerificationResult.Verified) {
        val safeTarget = resolveSafeOtaFile(context.cacheDir)
        if (verified.apkFile.canonicalPath != safeTarget.canonicalPath || !verified.apkFile.isFile) {
            throw SecurityException("Yalnızca doğrulanmış OTA önbellek APK'sı kurulabilir.")
        }
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            verified.apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    /**
     * İzinli GitHub alan adları dışına çıkmadan en fazla 5 HTTPS yönlendirmesini güvenli takip eder.
     */
    private fun openSecureGetFollowingRedirects(
        initialUrl: String,
        acceptHeader: String,
        etag: String?
    ): HttpsURLConnection {
        var currentUrl = initialUrl
        var remainingHops = MAX_REDIRECT_HOPS

        while (true) {
            requireHttpsUrl(currentUrl)
            val conn = (URL(currentUrl).openConnection() as? HttpsURLConnection)
                ?: throw SecurityException("Yalnızca HTTPS bağlantıları desteklenir.")
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.useCaches = false
            conn.setRequestProperty("Accept", acceptHeader)
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (!etag.isNullOrBlank() && currentUrl == initialUrl) {
                conn.setRequestProperty("If-None-Match", etag.trim())
            }

            val status = conn.responseCode
            if (status in REDIRECT_STATUS_CODES) {
                val location = conn.getHeaderField("Location")?.trim()
                conn.disconnect()
                if (location.isNullOrEmpty()) {
                    throw IOException("Yönlendirme yanıtında Location başlığı eksik (HTTP $status).")
                }
                if (remainingHops <= 0) {
                    throw IOException("Çok fazla HTTP yönlendirmesi tespit edildi.")
                }
                val resolved = URI(currentUrl).resolve(location).toString()
                requireHttpsUrl(resolved)
                currentUrl = resolved
                remainingHops--
                continue
            }
            return conn
        }
    }

    private fun getInstalledVersionCode(context: Context): Long {
        val info = getInstalledPackageInfo(context)
        return info.longVersionCode
    }

    private fun getInstalledSigningFingerprints(context: Context): Set<String> {
        val info = getInstalledPackageInfo(context)
        return extractSigningFingerprints(info)
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(context: Context): PackageInfo {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyDownloadedApkArchive(
        context: Context,
        apkFile: File,
        expectedPackageName: String,
        installedVersionCode: Long,
        expectedVersionCode: Int,
        installedSigningFingerprints: Set<String>
    ): OtaVerificationResult {
        val pm = context.packageManager
        val archiveInfo: PackageInfo = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        }) ?: run {
            deleteQuietly(apkFile)
            return OtaVerificationResult.Rejected(
                RejectionCode.SIGNATURE_MISMATCH,
                "İndirilen APK arşivi ayrıştırılamadı veya imzasız."
            )
        }

        val archiveFingerprints = extractSigningFingerprints(archiveInfo)
        return verifyArchiveMetadataAndSignatures(
            apkFile = apkFile,
            archivePackageName = archiveInfo.packageName,
            expectedPackageName = expectedPackageName,
            archiveVersionCode = archiveInfo.longVersionCode,
            installedVersionCode = installedVersionCode,
            expectedVersionCode = expectedVersionCode.toLong(),
            archiveSigningFingerprints = archiveFingerprints,
            installedSigningFingerprints = installedSigningFingerprints
        )
    }

    private fun extractSigningFingerprints(packageInfo: PackageInfo): Set<String> {
        val signingInfo = packageInfo.signingInfo ?: return emptySet()
        val signatures: Array<Signature> = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()

        return signatures.mapTo(linkedSetOf()) { sig ->
            sha256Hex(sig.toByteArray())
        }
    }

    companion object {
        const val DEFAULT_RELEASES_LATEST_URL = "https://api.github.com/repos/v1ENIAC/owlwatch/releases/latest"
        const val USER_AGENT = "Owlwatch-Android"
        const val OTA_SUBDIR = "ota"
        const val OTA_APK_FILENAME = "owlwatch-update.apk"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 30_000
        const val MAX_APK_BYTES = 150L * 1024L * 1024L
        const val MAX_JSON_DEPTH = 32
        const val MAX_REDIRECT_HOPS = 5

        const val PRIVATE_REPO_404_MESSAGE =
            "GitHub reposu Private olduğu için doğrudan sürüm alınamadı. " +
                "Doğrudan GitHub güncellemesi için v1ENIAC/owlwatch deposunu Public yapın (repoda hiçbir gizli anahtar yoktur)."

        val ALLOWED_OTA_HOSTS: Set<String> = setOf(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )

        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val STREAM_BUFFER_BYTES = 16 * 1024
        private val SAFE_APK_FILENAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,120}\\.apk$")
        private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

        /**
         * Yalnızca HTTPS şemasına ve izinli GitHub OTA alan adlarına sahip geçerli URL'leri kabul eder.
         */
        fun requireHttpsUrl(rawUrl: String): URI {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) {
                throw SecurityException("OTA URL boş olamaz.")
            }
            val uri = try {
                URI(trimmed)
            } catch (err: Exception) {
                throw SecurityException("Geçersiz OTA URL biçimi.", err)
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                throw SecurityException("Güvensiz URL şeması reddedildi (yalnızca HTTPS izinli): ${uri.scheme}")
            }
            val host = uri.host?.lowercase()
            if (host.isNullOrBlank()) {
                throw SecurityException("OTA URL ana bilgisayar adı içermelidir.")
            }
            if (host !in ALLOWED_OTA_HOSTS) {
                throw SecurityException("İzinli olmayan OTA sunucusu reddedildi: $host")
            }
            return uri
        }

        /**
         * GitHub `/releases/latest` JSON yanıtından `release-manifest.json` ve `.apk` varlıklarının
         * `browser_download_url` adreslerini çıkarır ve her URL'yi `ALLOWED_OTA_HOSTS` ile doğrular.
         */
        fun parseGithubLatestRelease(jsonText: String): GithubReleaseAssets {
            val root = SimpleJsonParser(jsonText, maxDepth = MAX_JSON_DEPTH).parseObject()
            val tagName = root.optionalString("tag_name") ?: ""
            val rawAssets = root["assets"] as? List<*>
                ?: throw IllegalArgumentException("GitHub release yanıtında 'assets' listesi eksik.")

            var manifestUrl: String? = null
            val apkUrls = linkedMapOf<String, String>()

            for (item in rawAssets) {
                @Suppress("UNCHECKED_CAST")
                val asset = item as? Map<String, Any?> ?: continue
                val name = asset.optionalString("name") ?: continue
                val url = asset.optionalString("browser_download_url") ?: continue

                if (name == "release-manifest.json") {
                    requireHttpsUrl(url)
                    manifestUrl = url
                } else if (SAFE_APK_FILENAME_REGEX.matches(name) && !name.contains("..")) {
                    requireHttpsUrl(url)
                    apkUrls[name] = url
                }
            }

            if (manifestUrl == null) {
                throw IllegalArgumentException("GitHub sürümünde 'release-manifest.json' dosyası bulunamadı.")
            }
            return GithubReleaseAssets(
                tagName = tagName,
                manifestDownloadUrl = manifestUrl,
                apkDownloadUrls = apkUrls
            )
        }

        /**
         * `cacheDir/ota/owlwatch-update.apk` hedef yolunu path traversal kontrolüyle çözümler.
         */
        fun resolveSafeOtaFile(cacheDir: File, fileName: String = OTA_APK_FILENAME): File {
            val cleanName = fileName.trim()
            if (!SAFE_APK_FILENAME_REGEX.matches(cleanName) || cleanName.contains("..")) {
                throw SecurityException("Path traversal girişimi reddedildi: $fileName")
            }
            val otaDir = File(cacheDir, OTA_SUBDIR)
            if (!otaDir.exists() && !otaDir.mkdirs()) {
                throw IOException("OTA önbellek dizini oluşturulamadı: ${otaDir.absolutePath}")
            }
            val canonicalDir = otaDir.canonicalFile
            val target = File(canonicalDir, cleanName).canonicalFile
            if (target.parentFile?.canonicalPath != canonicalDir.canonicalPath) {
                throw SecurityException("OTA hedef dosyası izinli önbellek dizini dışına çıkıyor.")
            }
            return target
        }

        /**
         * `release-manifest.json` metnini bağımlılıksız, derinlik sınırlı saf JVM JSON ayrıştırıcıyla doğrular.
         */
        fun parseManifest(jsonText: String): ReleaseManifest {
            val root = SimpleJsonParser(jsonText, maxDepth = MAX_JSON_DEPTH).parseObject()
            val appId = root.requireString("appId")
            val versionCode = root.requireInt("versionCode")
            val versionName = root.requireString("versionName")
            val minSdk = root.optionalInt("minSdk") ?: 28
            val releasedAt = root.optionalString("releasedAt") ?: ""
            val rawApks = root["apks"] as? List<*>
                ?: throw IllegalArgumentException("Manifest 'apks' listesi eksik veya geçersiz.")

            if (versionCode <= 0) {
                throw IllegalArgumentException("Manifest 'versionCode' pozitif olmalıdır.")
            }

            val apks = rawApks.map { item ->
                @Suppress("UNCHECKED_CAST")
                val obj = item as? Map<String, Any?>
                    ?: throw IllegalArgumentException("APK girdisi JSON nesnesi olmalıdır.")
                val abi = obj.requireString("abi")
                val fileName = obj.requireString("fileName")
                if (!SAFE_APK_FILENAME_REGEX.matches(fileName) || fileName.contains("..")) {
                    throw IllegalArgumentException("Manifestte geçersiz APK dosya adı: $fileName")
                }
                val sha256 = normalizeSha256Hex(obj.requireString("sha256"))
                val sizeBytes = obj.optionalLong("sizeBytes") ?: 0L
                if (sizeBytes < 0L || sizeBytes > MAX_APK_BYTES) {
                    throw IllegalArgumentException("Manifest APK boyutu sınır dışında: $sizeBytes")
                }
                ApkArtifact(abi = abi, fileName = fileName, sha256 = sha256, sizeBytes = sizeBytes)
            }
            if (apks.isEmpty()) {
                throw IllegalArgumentException("Manifest en az bir geçerli APK içermelidir.")
            }
            return ReleaseManifest(
                appId = appId,
                versionCode = versionCode,
                versionName = versionName,
                minSdk = minSdk,
                releasedAt = releasedAt,
                apks = apks
            )
        }

        /**
         * Yalnızca `manifest.versionCode > currentVersionCode` ve cihaz SDK'sı `minSdk` koşulunu
         * karşılıyorsa güncelleme var kabul eder (downgrade koruması).
         */
        fun isUpdateAvailable(
            currentVersionCode: Int,
            manifest: ReleaseManifest,
            deviceSdkInt: Int = 28
        ): Boolean {
            return manifest.versionCode > currentVersionCode && deviceSdkInt >= manifest.minSdk
        }

        /**
         * Cihazın desteklediği ABI sırasına göre en uygun APK'yı seçer; yoksa yalnızca `universal`
         * APK'ya düşer. Hiçbir uyumlu ABI bulunamazsa `null` döner.
         */
        fun selectBestApkForAbis(
            apks: List<ApkArtifact>,
            supportedAbis: List<String>
        ): ApkArtifact? {
            for (abi in supportedAbis) {
                val match = apks.firstOrNull { it.abi.equals(abi, ignoreCase = true) }
                if (match != null) return match
            }
            return apks.firstOrNull { it.abi.equals("universal", ignoreCase = true) }
        }

        /**
         * Akış (streaming) olarak `input` içeriğini `targetFile`'a yazar ve aynı anda SHA-256 hesaplar.
         * Uyuşmazlık veya boyut aşımında hedef dosyayı derhal siler.
         */
        fun streamAndVerifySha256(
            input: InputStream,
            targetFile: File,
            expectedSha256Hex: String,
            maxBytes: Long = MAX_APK_BYTES,
            expectedTotalBytes: Long = -1L,
            onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
        ): OtaVerificationResult {
            val normalizedExpected = try {
                normalizeSha256Hex(expectedSha256Hex)
            } catch (err: IllegalArgumentException) {
                deleteQuietly(targetFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.INVALID_MANIFEST,
                    err.message ?: "Beklenen SHA-256 biçimi geçersiz"
                )
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var totalRead = 0L
            val buffer = ByteArray(STREAM_BUFFER_BYTES)

            try {
                targetFile.parentFile?.mkdirs()
                FileOutputStream(targetFile).use { output ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        totalRead += count
                        if (totalRead > maxBytes) {
                            output.close()
                            deleteQuietly(targetFile)
                            return OtaVerificationResult.Rejected(
                                RejectionCode.SIZE_LIMIT_EXCEEDED,
                                "APK boyutu izinli sınırı aşıyor ($maxBytes bayt)."
                            )
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        onProgress?.invoke(totalRead, expectedTotalBytes)
                    }
                    output.fd.sync()
                }
            } catch (err: IOException) {
                deleteQuietly(targetFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.IO_ERROR,
                    err.message ?: "APK dosyası yazılırken G/Ç hatası oluştu."
                )
            }

            val actualHex = toHex(digest.digest())
            val expectedBytes = normalizedExpected.toByteArray(StandardCharsets.US_ASCII)
            val actualBytes = actualHex.toByteArray(StandardCharsets.US_ASCII)
            if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
                deleteQuietly(targetFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.SHA256_MISMATCH,
                    "APK SHA-256 özeti uyuşmadı; dosya güvenlik gereği silindi."
                )
            }
            return OtaVerificationResult.Verified(
                apkFile = targetFile,
                sha256Hex = actualHex,
                signingCertSha256Hex = ""
            )
        }

        /**
         * İndirilen APK'nın paket adı, sürüm kodu (anti-downgrade) ve imza sertifikası SHA-256
         * parmak izlerini kurulu uygulamayla birebir doğrular. Uyuşmazlıkta dosyayı derhal siler.
         */
        fun verifyArchiveMetadataAndSignatures(
            apkFile: File,
            archivePackageName: String?,
            expectedPackageName: String,
            archiveVersionCode: Long,
            installedVersionCode: Long,
            expectedVersionCode: Long,
            archiveSigningFingerprints: Set<String>,
            installedSigningFingerprints: Set<String>
        ): OtaVerificationResult {
            if (archivePackageName != expectedPackageName) {
                deleteQuietly(apkFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.PACKAGE_ID_MISMATCH,
                    "APK paket adı uyuşmuyor: beklenen=$expectedPackageName, gelen=$archivePackageName"
                )
            }
            if (archiveVersionCode <= installedVersionCode || archiveVersionCode < expectedVersionCode) {
                deleteQuietly(apkFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.DOWNGRADE_BLOCKED,
                    "Sürüm düşürme (downgrade) engellendi: kurulu=$installedVersionCode, arşiv=$archiveVersionCode"
                )
            }
            if (!verifySigningFingerprints(installedSigningFingerprints, archiveSigningFingerprints)) {
                deleteQuietly(apkFile)
                return OtaVerificationResult.Rejected(
                    RejectionCode.SIGNATURE_MISMATCH,
                    "APK imza sertifikası parmak izi kurulu uygulamayla eşleşmedi; dosya silindi."
                )
            }
            return OtaVerificationResult.Verified(
                apkFile = apkFile,
                sha256Hex = "",
                signingCertSha256Hex = archiveSigningFingerprints.first()
            )
        }

        fun verifySigningFingerprints(
            installedFingerprints: Set<String>,
            downloadedApkFingerprints: Set<String>
        ): Boolean {
            if (installedFingerprints.isEmpty() || downloadedApkFingerprints.isEmpty()) return false
            if (installedFingerprints.size != downloadedApkFingerprints.size) return false

            val normalizedInstalled = installedFingerprints.mapNotNull {
                runCatching { normalizeSha256Hex(it) }.getOrNull()
            }.sorted()
            val normalizedDownloaded = downloadedApkFingerprints.mapNotNull {
                runCatching { normalizeSha256Hex(it) }.getOrNull()
            }.sorted()

            if (normalizedInstalled.size != installedFingerprints.size ||
                normalizedDownloaded.size != downloadedApkFingerprints.size
            ) {
                return false
            }

            var allMatch = true
            for (i in normalizedInstalled.indices) {
                val a = normalizedInstalled[i].toByteArray(StandardCharsets.US_ASCII)
                val b = normalizedDownloaded[i].toByteArray(StandardCharsets.US_ASCII)
                if (!MessageDigest.isEqual(a, b)) {
                    allMatch = false
                }
            }
            return allMatch
        }

        fun normalizeSha256Hex(raw: String): String {
            val cleaned = raw.trim().replace(":", "").lowercase()
            if (!SHA256_HEX_REGEX.matches(cleaned)) {
                throw IllegalArgumentException("Geçersiz SHA-256 parmak izi biçimi.")
            }
            return cleaned
        }

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return toHex(digest)
        }

        private fun toHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            val hexDigits = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = hexDigits[v ushr 4]
                chars[i * 2 + 1] = hexDigits[v and 0x0F]
            }
            return String(chars)
        }

        private fun deleteQuietly(file: File) {
            runCatching {
                if (file.exists()) file.delete()
            }
        }

        private fun Map<String, Any?>.requireString(key: String): String {
            val v = this[key] as? String
            if (v.isNullOrBlank()) throw IllegalArgumentException("Manifest alanı eksik veya boş: $key")
            return v
        }

        private fun Map<String, Any?>.optionalString(key: String): String? =
            (this[key] as? String)?.takeIf { it.isNotBlank() }

        private fun Map<String, Any?>.requireInt(key: String): Int {
            val n = this[key] as? Number
                ?: throw IllegalArgumentException("Manifest tamsayı alanı eksik: $key")
            return n.toInt()
        }

        private fun Map<String, Any?>.optionalInt(key: String): Int? =
            (this[key] as? Number)?.toInt()

        private fun Map<String, Any?>.optionalLong(key: String): Long? =
            (this[key] as? Number)?.toLong()
    }

    /**
     * Saf JVM birim testlerinde `org.json` bağımlılığı olmadan çalışan,
     * derinlik sınırlı (`maxDepth = 32`) kompakt RFC 8259 JSON ayrıştırıcı.
     */
    private class SimpleJsonParser(
        private val src: String,
        private val maxDepth: Int = MAX_JSON_DEPTH
    ) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWhitespace()
            val obj = readObject(depth = 1)
            skipWhitespace()
            if (pos != src.length) {
                throw IllegalArgumentException("JSON sonunda beklenmeyen karakter.")
            }
            return obj
        }

        private fun checkDepth(depth: Int) {
            if (depth > maxDepth) {
                throw IllegalArgumentException("JSON derinlik sınırı aşıldı (maks $maxDepth).")
            }
        }

        private fun readValue(depth: Int): Any? {
            skipWhitespace()
            if (pos >= src.length) throw IllegalArgumentException("Beklenmeyen JSON sonu.")
            return when (src[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't', 'f' -> readBoolean()
                'n' -> readNull()
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Geçersiz JSON karakteri: ${src[pos]}")
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            checkDepth(depth)
            expect('{')
            skipWhitespace()
            val map = linkedMapOf<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                expect(':')
                val value = readValue(depth)
                map[key] = value
                skipWhitespace()
                when {
                    peek(',') -> pos++
                    peek('}') -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("JSON nesnesinde ',' veya '}' bekleniyordu.")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            checkDepth(depth)
            expect('[')
            skipWhitespace()
            val list = mutableListOf<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth))
                skipWhitespace()
                when {
                    peek(',') -> pos++
                    peek(']') -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("JSON dizisinde ',' veya ']' bekleniyordu.")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Tamamlanmamış kaçış dizisi.")
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Geçersiz unicode kaçışı.")
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Bilinmeyen kaçış karakteri: \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Kapatılmamış JSON metni.")
        }

        private fun readNumber(): Number {
            val start = pos
            if (peek('-')) pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw IllegalArgumentException("Geçersiz sayı: $token")
            } else {
                token.toLongOrNull() ?: throw IllegalArgumentException("Geçersiz tamsayı: $token")
            }
        }

        private fun readBoolean(): Boolean = when {
            src.startsWith("true", pos) -> { pos += 4; true }
            src.startsWith("false", pos) -> { pos += 5; false }
            else -> throw IllegalArgumentException("Geçersiz boolean değeri.")
        }

        private fun readNull(): Any? {
            if (!src.startsWith("null", pos)) throw IllegalArgumentException("Geçersiz null değeri.")
            pos += 4
            return null
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun peek(expected: Char): Boolean = pos < src.length && src[pos] == expected

        private fun expect(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("'$expected' bekleniyordu.")
            }
            pos++
        }
    }
}
