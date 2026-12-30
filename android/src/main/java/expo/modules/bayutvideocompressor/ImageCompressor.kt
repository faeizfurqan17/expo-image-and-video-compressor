package expo.modules.bayutvideocompressor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Image compressor: decode at reduced size → orient and resize → compress → EXIF copy → save.
 */
object ImageCompressor {
    private const val TAG = "ImageCompressor"

    // EXIF tags to preserve from source image
    private val EXIF_TAGS = arrayOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_WHITE_BALANCE,
    )

    data class ImageCompressConfig(
        val maxWidth: Int = 1280,
        val maxHeight: Int = 1280,
        val quality: Float = 0.8f,
        val output: String = "jpg",
        val input: String = "uri",
    )

    /**
     * Main entry point: compress an image.
     * Returns the URI of the compressed image, or the original if compression didn't reduce size.
     */
    fun compress(context: Context, value: String, config: ImageCompressConfig): String {
        val isPng = config.output == "png"
        val uri = if (config.input == "base64") null else parseFileUri(value)
        val bytes = if (uri == null) decodeBase64(value) else null
        val open: () -> InputStream = {
            bytes?.inputStream() ?: context.contentResolver.openInputStream(uri!!)
                ?: throw CompressionException("Failed to load image from: $value")
        }

        val exif = readExif(open)
        val bitmap = decode(open, exif, config, opaque = !isPng)

        val outputFile = File(context.cacheDir, "compressed_img_${UUID.randomUUID()}.${if (isPng) "png" else "jpg"}")
        try {
            outputFile.outputStream().buffered().use { stream ->
                val format = if (isPng) CompressFormat.PNG else CompressFormat.JPEG
                val quality = (config.quality * 100).roundToInt().coerceIn(0, 100)
                if (!bitmap.compress(format, quality, stream)) throw CompressionException("Failed to encode image")
            }
            if (uri != null && exif != null) copyExif(exif, outputFile)

            // Return the original if compressing didn't help
            if (uri != null) {
                val originalSize = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0
                if (originalSize > 0 && outputFile.length() >= originalSize) {
                    outputFile.delete()
                    return uri.toString()
                }
            }
        } catch (e: Throwable) {
            outputFile.delete()
            throw e
        } finally {
            bitmap.recycle()
        }
        return "file://${outputFile.absolutePath}"
    }

    private fun decodeBase64(value: String): ByteArray =
        Base64.decode(value.replace(Regex("^data:image/.*;(?:charset=.{3,5};)?base64,"), ""), Base64.DEFAULT)

    private fun decode(
        open: () -> InputStream, exif: ExifInterface?, config: ImageCompressConfig, opaque: Boolean,
    ): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw CompressionException("Failed to load image")

        val matrix = orientationMatrix(exif)
        val isRotated = matrix.values()[Matrix.MSCALE_X] == 0f
        val width = if (isRotated) options.outHeight else options.outWidth
        val height = if (isRotated) options.outWidth else options.outHeight
        val scale = minOf(1f, config.maxWidth.toFloat() / width, config.maxHeight.toFloat() / height)
        val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)

        // JPEG can be decoded at 1/2, 1/4 or 1/8 size directly, which is faster and needs a fraction of
        // the memory. For other formats this would just skip pixels.
        options.inJustDecodeBounds = false
        if (options.outMimeType == "image/jpeg") {
            var sample = 1
            while (sample < 8 && scale * sample * 2 <= 1f) sample *= 2
            options.inSampleSize = sample
        }
        var bitmap = open().use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw CompressionException("Failed to decode image")

        // Bilinear filtering looks sharp up to a factor of 4, but skips too many pixels beyond that
        val longTarget = maxOf(targetWidth, targetHeight)
        while (maxOf(bitmap.width, bitmap.height) >= longTarget * 4) {
            val half = Bitmap.createScaledBitmap(
                bitmap, (bitmap.width / 2).coerceAtLeast(1), (bitmap.height / 2).coerceAtLeast(1), true,
            )
            bitmap.recycle()
            bitmap = half
        }

        val fillBackground = opaque && bitmap.hasAlpha()
        if (matrix.isIdentity && !fillBackground && bitmap.width == targetWidth && bitmap.height == targetHeight) {
            return bitmap
        }

        // Rotate and scale in one step: center on the origin, orient, scale, move to the center of the target
        val transform = Matrix().apply {
            postTranslate(-bitmap.width / 2f, -bitmap.height / 2f)
            postConcat(matrix)
            postScale(
                targetWidth.toFloat() / (if (isRotated) bitmap.height else bitmap.width),
                targetHeight.toFloat() / (if (isRotated) bitmap.width else bitmap.height),
            )
            postTranslate(targetWidth / 2f, targetHeight / 2f)
        }
        val result = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        // JPEG has no transparency, which would turn black
        if (fillBackground) canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, transform, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        bitmap.recycle()
        return result
    }

    private fun Matrix.values() = FloatArray(9).also { getValues(it) }

    private fun orientationMatrix(exif: ExifInterface?) = Matrix().apply {
        when (exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setScale(-1f, -1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> setValues(floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f))
            ExifInterface.ORIENTATION_ROTATE_90 -> setValues(floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f))
            ExifInterface.ORIENTATION_TRANSVERSE -> setValues(floatArrayOf(0f, -1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f))
            ExifInterface.ORIENTATION_ROTATE_270 -> setValues(floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f))
        }
    }

    private fun readExif(open: () -> InputStream): ExifInterface? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        return try {
            open().use { ExifInterface(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read EXIF info", e)
            null
        }
    }

    private fun copyExif(source: ExifInterface, file: File) {
        try {
            val target = ExifInterface(file.absolutePath)
            for (tag in EXIF_TAGS) {
                if (target.getAttribute(tag) == null) {
                    source.getAttribute(tag)?.let { target.setAttribute(tag, it) }
                }
            }
            target.saveAttributes()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to copy EXIF info", e)
        }
    }
}

/** Accepts file:// and content:// URIs as well as plain paths. */
internal fun parseFileUri(value: String): Uri {
    if (value.isBlank()) throw CompressionException("The file URI is empty")
    return if (value.startsWith("/")) Uri.fromFile(File(value)) else Uri.parse(value)
}
