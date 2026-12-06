package tr.net.projecttienediagadv.owlwatch.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * `ACTION_OPEN_DOCUMENT` ile seçilen arka plan görselini depolama izni gerektirmeden
 * `ContentResolver` üzerinden okuyup ekran boyutuna göre OOM korumalı (`inSampleSize`)
 * ölçekleyerek uygulama içi `filesDir/bg_custom.jpg` konumuna kaydeden ve temizleyen yardımcı.
 */
class BackgroundImageManager(private val context: Context) {

    private val backgroundFile: File
        get() = File(context.filesDir, CUSTOM_BACKGROUND_FILENAME)

    /**
     * Seçilen [uri] görselini ekran boyutlarına ([targetWidthPx] x [targetHeightPx]) uygun
     * şekilde ölçekleyip `filesDir/bg_custom.jpg` dosyasına JPEG olarak kaydeder.
     *
     * @return Kaydedilen dosyanın mutlak yolu veya işlem başarısızsa `null`.
     */
    fun importFromUri(
        uri: Uri,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): String? {
        val safeWidth = targetWidthPx.coerceIn(MIN_TARGET_DIMENSION, MAX_TARGET_DIMENSION)
        val safeHeight = targetHeightPx.coerceIn(MIN_TARGET_DIMENSION, MAX_TARGET_DIMENSION)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val openedBounds = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        }.isSuccess
        if (!openedBounds || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(
                srcWidth = bounds.outWidth,
                srcHeight = bounds.outHeight,
                reqWidth = safeWidth,
                reqHeight = safeHeight
            )
            inPreferredConfig = Bitmap.Config.RGB_565
        }

        val decoded = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        }.getOrNull() ?: return null

        val scaled = scaleDownIfNeeded(decoded, safeWidth, safeHeight)
        val tempFile = File(context.filesDir, "$CUSTOM_BACKGROUND_FILENAME.tmp")
        val targetFile = backgroundFile

        return try {
            FileOutputStream(tempFile).use { out ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    return null
                }
                out.flush()
            }
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            targetFile.absolutePath
        } catch (_: Exception) {
            tempFile.delete()
            null
        } finally {
            if (scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (!decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    /**
     * Kayıtlı özel arka plan görselini [targetWidthPx] x [targetHeightPx] sınırlarına göre
     * OOM korumalı olarak bellek içine yükler.
     */
    fun loadBackgroundBitmap(
        path: String?,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): Bitmap? {
        val file = resolveBackgroundFile(path) ?: return null
        if (!file.exists() || !file.isFile) return null

        val safeWidth = targetWidthPx.coerceIn(MIN_TARGET_DIMENSION, MAX_TARGET_DIMENSION)
        val safeHeight = targetHeightPx.coerceIn(MIN_TARGET_DIMENSION, MAX_TARGET_DIMENSION)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(
                srcWidth = bounds.outWidth,
                srcHeight = bounds.outHeight,
                reqWidth = safeWidth,
                reqHeight = safeHeight
            )
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching {
            BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
        }.getOrNull()
    }

    /**
     * Uygulama içi özel arka plan görselini siler.
     */
    fun clearBackground(path: String? = null): Boolean {
        var deleted = false
        val defaultFile = backgroundFile
        if (defaultFile.exists()) {
            deleted = defaultFile.delete() || deleted
        }
        val customFile = resolveBackgroundFile(path)
        if (customFile != null && customFile != defaultFile && customFile.exists()) {
            deleted = customFile.delete() || deleted
        }
        return deleted
    }

    fun hasCustomBackground(path: String?): Boolean {
        val file = resolveBackgroundFile(path) ?: return false
        return file.exists() && file.isFile && file.length() > 0L
    }

    private fun resolveBackgroundFile(path: String?): File? {
        val candidate = if (!path.isNullOrBlank()) File(path) else backgroundFile
        val canonicalFilesDir = runCatching { context.filesDir.canonicalPath }.getOrNull() ?: return null
        val canonicalCandidate = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
        // Yalnızca uygulama içi filesDir altındaki dosyalara izin ver.
        return if (canonicalCandidate.startsWith(canonicalFilesDir)) candidate else null
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= maxWidth && height <= maxHeight) {
            return bitmap
        }
        val ratio = min(maxWidth.toFloat() / width.toFloat(), maxHeight.toFloat() / height.toFloat())
        val targetW = max(1, (width * ratio).toInt())
        val targetH = max(1, (height * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    companion object {
        const val CUSTOM_BACKGROUND_FILENAME = "bg_custom.jpg"
        private const val JPEG_QUALITY = 85
        private const val MIN_TARGET_DIMENSION = 256
        private const val MAX_TARGET_DIMENSION = 2560

        fun calculateInSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            reqWidth: Int,
            reqHeight: Int,
        ): Int {
            if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) {
                return 1
            }
            var inSampleSize = 1
            if (srcHeight > reqHeight || srcWidth > reqWidth) {
                val halfHeight = srcHeight / 2
                val halfWidth = srcWidth / 2
                while ((halfHeight / inSampleSize) >= reqHeight &&
                    (halfWidth / inSampleSize) >= reqWidth
                ) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize
        }
    }
}
