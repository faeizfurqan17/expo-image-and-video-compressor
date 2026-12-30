package expo.modules.bayutvideocompressor

import android.net.Uri
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class BayutVideoCompressorModule : Module() {
    private val sessions = ConcurrentHashMap<String, AtomicBoolean>()

    // Devices only have a few hardware codecs, and a large bitmap takes a lot of memory.
    // Requests of the same kind are therefore handled one after the other.
    private val videoLock = Mutex()
    private val imageLock = Mutex()

    override fun definition() = ModuleDefinition {
        Name("BayutVideoCompressor")

        Events("onCompressProgress", "onBackgroundTaskExpired")

        // MARK: - Compress

        // Runs on its own thread: the default queue is shared by all Expo modules,
        // so blocking it would freeze their async functions until the video is done.
        AsyncFunction("compress") Coroutine { fileUrl: String, options: Map<String, Any?> ->
            val uuid = options["uuid"] as? String ?: UUID.randomUUID().toString()
            // May already exist if it was cancelled before it started
            val cancelled = sessions.getOrPut(uuid) { AtomicBoolean(false) }
            try {
                withContext(Dispatchers.IO) {
                    videoLock.withLock { compressVideo(fileUrl, options, uuid, cancelled) }
                }
            } finally {
                sessions.remove(uuid)
            }
        }

        // MARK: - Image Compress

        AsyncFunction("image_compress") Coroutine { value: String, options: Map<String, Any?> ->
            val context = appContext.reactContext
                ?: throw IllegalStateException("React context not available")
            val config = ImageCompressor.ImageCompressConfig(
                maxWidth = options.positiveInt("maxWidth") ?: 1280,
                maxHeight = options.positiveInt("maxHeight") ?: 1280,
                quality = (options["quality"] as? Number)?.toFloat() ?: 0.8f,
                output = options["output"] as? String ?: "jpg",
                input = options["input"] as? String ?: "uri",
            )
            withContext(Dispatchers.IO) {
                imageLock.withLock { ImageCompressor.compress(context, value, config) }
            }
        }

        // MARK: - Cancel

        Function("cancel") { uuid: String ->
            sessions.getOrPut(uuid) { AtomicBoolean(false) }.set(true)
        }

        // MARK: - Get Metadata

        AsyncFunction("getMetadata") { fileUrl: String ->
            val context = appContext.reactContext
                ?: throw IllegalStateException("React context not available")

            val retriever = android.media.MediaMetadataRetriever()
            val uri = parseFileUri(fileUrl)

            try {
                // file:// URIs need setDataSource(path), content:// URIs need setDataSource(context, uri)
                if (uri.scheme == "file") {
                    val path = uri.path ?: throw IllegalArgumentException("Invalid file URI: $fileUrl")
                    retriever.setDataSource(path)
                } else {
                    retriever.setDataSource(context, uri)
                }

                val width = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val bitrate = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0

                val fileSize = getFileSizeFromUri(uri)

                mapOf(
                    "width" to width,
                    "height" to height,
                    "duration" to (duration / 1000.0),
                    "size" to fileSize,
                    "bitrate" to bitrate,
                    "extension" to "mp4"
                )
            } finally {
                retriever.release()
            }
        }

        // MARK: - Background Task (Android is more lenient, but we support the API)

        AsyncFunction("activateBackgroundTask") {
            "android-background-task"
        }

        AsyncFunction("deactivateBackgroundTask") {
            // No-op on Android
        }
    }

    private fun compressVideo(
        fileUrl: String, options: Map<String, Any?>, uuid: String, cancelled: AtomicBoolean,
    ): String {
        val context = appContext.reactContext
            ?: throw IllegalStateException("React context not available")
        val inputUri = parseFileUri(fileUrl)

        // `minimumFileSizeForCompress` is in MB
        val minimumFileSize = (options["minimumFileSizeForCompress"] as? Number)?.toDouble() ?: 0.0
        if (minimumFileSize > 0 && getFileSizeFromUri(inputUri) <= minimumFileSize * 1024 * 1024) {
            return fileUrl
        }

        val config = VideoCompressor.CompressConfig(
            maxSize = options.positiveInt("maxSize") ?: 1080,
            bitrate = options.positiveInt("bitrate") ?: 0,
            codec = options["codec"] as? String ?: "h264",
            speed = options["speed"] as? String ?: "ultrafast",
            fps = options.positiveInt("fps") ?: 0,
            progressDivider = options.positiveInt("progressDivider") ?: 0,
        )
        val outputFile = File(context.cacheDir, "compressed_${UUID.randomUUID()}.mp4")
        val result = VideoCompressor(context).compress(inputUri, outputFile, config, cancelled) { progress ->
            sendEvent("onCompressProgress", mapOf("progress" to progress, "uuid" to uuid))
        }
        return "file://$result"
    }

    private fun Map<String, Any?>.positiveInt(key: String): Int? =
        (this[key] as? Number)?.toInt()?.takeIf { it > 0 }

    private fun getFileSizeFromUri(uri: Uri): Long {
        if (uri.scheme == "file") {
            val path = uri.path ?: return 0
            return try {
                File(path).length()
            } catch (e: Exception) {
                0
            }
        }

        val context = appContext.reactContext ?: return 0
        return try {
            val fd = context.contentResolver.openFileDescriptor(uri, "r")
            val size = fd?.statSize ?: 0
            fd?.close()
            size
        } catch (e: Exception) {
            0
        }
    }
}
