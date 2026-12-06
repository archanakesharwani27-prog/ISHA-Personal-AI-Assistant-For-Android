package com.aura.assistant.plugins

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

data class VideoEditRequest(
    val sourcePathOrQuery: String,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val muteAudio: Boolean = false,
    val backgroundAudioPathOrQuery: String = "",
    val overlayText: String = "",
    val speed: Float = 1.0f,
    val outputFileName: String = ""
)

data class DeviceMediaAsset(
    val uriString: String,
    val displayName: String,
    val filePath: String,
    val durationMs: Long,
    val sizeBytes: Long
)

/**
 * On-device ISHA Video Studio powered by Jetpack Media3 Transformer.
 * Supports real hardware-accelerated MP4 trimming, audio removal, background music mixing,
 * burned text captions/overlays, playback speed scaling, and MediaStore gallery export.
 */
object IshaVideoStudioEngine {

    private const val TAG = "IshaVideoStudio"
    private const val QA_DIR_NAME = "ISHA_Studio"

    /**
     * Parses duration expressions such as "15", "15s", "1500ms", "1:30", or "00:01:30" to milliseconds.
     */
    fun parseTimeToMillis(raw: String?): Long? {
        val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isBlank()) return null

        if (clean.endsWith("ms")) {
            return clean.removeSuffix("ms").trim().toDoubleOrNull()?.takeIf { it >= 0.0 }?.toLong()
        }
        if (clean.endsWith("s")) {
            return clean.removeSuffix("s").trim().toDoubleOrNull()?.takeIf { it >= 0.0 }?.let { (it * 1000.0).toLong() }
        }
        if (':' in clean) {
            val parts = clean.split(':').map { it.trim().toDoubleOrNull() ?: return null }
            return when (parts.size) {
                2 -> ((parts[0] * 60.0 + parts[1]) * 1000.0).toLong().takeIf { it >= 0L }
                3 -> ((parts[0] * 3600.0 + parts[1] * 60.0 + parts[2]) * 1000.0).toLong().takeIf { it >= 0L }
                else -> null
            }
        }
        return clean.toDoubleOrNull()?.takeIf { it >= 0.0 }?.let { (it * 1000.0).toLong() }
    }

    fun sanitizeOutputFileName(raw: String?): String {
        val base = raw?.trim().orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .removeSuffix(".mp4")
            .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
            .trim('_')
        val stem = base.ifBlank {
            "isha_edit_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}"
        }.take(64)
        return "$stem.mp4"
    }

    fun validateRequest(req: VideoEditRequest): Pair<Boolean, String?> {
        if (req.startMs != null && req.startMs < 0L) {
            return false to "Start time negative nahi ho sakta Boss."
        }
        if (req.endMs != null && req.endMs <= 0L) {
            return false to "End time zero se bada hona chahiye Boss."
        }
        if (req.startMs != null && req.endMs != null && req.endMs <= req.startMs) {
            return false to "End time start time se bada hona chahiye Boss."
        }
        if (req.speed.isNaN() || req.speed < 0.25f || req.speed > 4.0f) {
            return false to "Video speed 0.25x se 4.0x ke beech honi chahiye Boss."
        }
        return true to null
    }

    fun discoverRecentVideos(context: Context, query: String = "", limit: Int = 15): List<DeviceMediaAsset> {
        val results = mutableListOf<DeviceMediaAsset>()
        val needle = query.trim().lowercase(Locale.ROOT)
        val uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATA
        )
        runCatching {
            context.contentResolver.query(
                uri,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durIdx = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val dataIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATA)

                while (cursor.moveToNext() && results.size < limit) {
                    val id = cursor.getLong(idIdx)
                    val name = cursor.getString(nameIdx).orEmpty()
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx).orEmpty() else ""
                    val dur = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val contentUri = ContentUris.withAppendedId(uri, id).toString()
                    val matches = needle.isBlank() ||
                        needle == "latest" ||
                        needle == "recent" ||
                        name.lowercase(Locale.ROOT).contains(needle) ||
                        path.lowercase(Locale.ROOT).contains(needle)
                    if (matches) {
                        results += DeviceMediaAsset(contentUri, name, path, dur, size)
                    }
                }
            }
        }
        return results
    }

    fun discoverAudioAsset(context: Context, queryOrPath: String): DeviceMediaAsset? {
        val clean = queryOrPath.trim()
        if (clean.isBlank()) return null
        val directFile = File(clean)
        if (directFile.exists() && directFile.isFile) {
            return DeviceMediaAsset(
                uriString = Uri.fromFile(directFile).toString(),
                displayName = directFile.name,
                filePath = directFile.absolutePath,
                durationMs = 0L,
                sizeBytes = directFile.length()
            )
        }
        val needle = clean.lowercase(Locale.ROOT)
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA
        )
        runCatching {
            context.contentResolver.query(
                uri,
                projection,
                null,
                null,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val durIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val dataIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx).orEmpty()
                    val path = if (dataIdx >= 0) cursor.getString(dataIdx).orEmpty() else ""
                    if (needle == "latest" || name.lowercase(Locale.ROOT).contains(needle) || path.lowercase(Locale.ROOT).contains(needle)) {
                        return DeviceMediaAsset(
                            uriString = ContentUris.withAppendedId(uri, cursor.getLong(idIdx)).toString(),
                            displayName = name,
                            filePath = path,
                            durationMs = if (durIdx >= 0) cursor.getLong(durIdx) else 0L,
                            sizeBytes = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                        )
                    }
                }
            }
        }
        return null
    }

    private fun resolveInputVideoUri(context: Context, pathOrQuery: String): Pair<Uri, String>? {
        val clean = pathOrQuery.trim()
        if (clean.startsWith("content://") || clean.startsWith("file://")) {
            return Uri.parse(clean) to clean.substringAfterLast('/')
        }
        if (clean.isNotBlank()) {
            val f = File(clean)
            if (f.exists() && f.isFile) {
                return Uri.fromFile(f) to f.name
            }
        }
        val query = if (clean.isBlank() || clean.equals("latest", ignoreCase = true) || clean.equals("recent", ignoreCase = true)) {
            ""
        } else {
            clean
        }
        val match = discoverRecentVideos(context, query, limit = 10).firstOrNull() ?: return null
        val uri = if (match.filePath.isNotBlank() && File(match.filePath).canRead()) {
            Uri.fromFile(File(match.filePath))
        } else {
            Uri.parse(match.uriString)
        }
        return uri to match.displayName.ifBlank { "video.mp4" }
    }

    private fun prepareOutputFile(context: Context, requestedName: String): File {
        val publicMovies = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            QA_DIR_NAME
        )
        val dir = if (runCatching { publicMovies.mkdirs() || publicMovies.isDirectory }.getOrDefault(false) &&
            publicMovies.canWrite()
        ) {
            publicMovies
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, QA_DIR_NAME).apply {
                mkdirs()
            }
        }
        val outFile = File(dir, sanitizeOutputFileName(requestedName))
        if (outFile.exists()) outFile.delete()
        return outFile
    }

    @OptIn(UnstableApi::class)
    suspend fun editVideo(context: Context, req: VideoEditRequest): JsonObject = withContext(Dispatchers.IO) {
        val out = JsonObject()
        val (valid, errMsg) = validateRequest(req)
        if (!valid) {
            out.addProperty("status", "error")
            out.addProperty("verified", false)
            out.addProperty("message", errMsg)
            return@withContext out
        }

        val resolved = resolveInputVideoUri(context, req.sourcePathOrQuery)
        if (resolved == null) {
            out.addProperty("status", "not_found")
            out.addProperty("verified", false)
            out.addProperty("message", "Gallery mein matching input video nahi mila Boss. 'list_device_videos' se check karein ya path batayein.")
            return@withContext out
        }
        val (inputUri, sourceName) = resolved

        val bgAudioAsset = if (req.backgroundAudioPathOrQuery.isNotBlank()) {
            discoverAudioAsset(context, req.backgroundAudioPathOrQuery).also {
                if (it == null) {
                    out.addProperty("status", "not_found")
                    out.addProperty("verified", false)
                    out.addProperty("message", "Requested audio track '${req.backgroundAudioPathOrQuery}' device par nahi mila Boss.")
                    return@withContext out
                }
            }
        } else {
            null
        }

        val outputFile = prepareOutputFile(context, req.outputFileName)

        // Build MediaItem with optional trim bounds
        val itemBuilder = MediaItem.Builder().setUri(inputUri)
        if (req.startMs != null || req.endMs != null) {
            val clipBuilder = MediaItem.ClippingConfiguration.Builder()
            req.startMs?.let { clipBuilder.setStartPositionMs(it) }
            req.endMs?.let { clipBuilder.setEndPositionMs(it) }
            itemBuilder.setClippingConfiguration(clipBuilder.build())
        }
        val baseMediaItem = itemBuilder.build()

        // Build Video & Audio Effects
        val videoEffects = mutableListOf<Effect>()
        val audioProcessors = mutableListOf<AudioProcessor>()

        if (req.speed != 1.0f) {
            videoEffects += SpeedChangeEffect(req.speed)
            audioProcessors += SonicAudioProcessor().apply { setSpeed(req.speed) }
        }
        if (req.overlayText.isNotBlank()) {
            val cleanText = " ${req.overlayText.trim()} "
            val spannable = SpannableString(cleanText).apply {
                setSpan(ForegroundColorSpan(android.graphics.Color.WHITE), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(BackgroundColorSpan(0x99000000.toInt()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val overlaySettings = OverlaySettings.Builder()
                .setBackgroundFrameAnchor(0f, -0.78f)
                .build()
            val textOverlay = TextOverlay.createStaticTextOverlay(spannable, overlaySettings)
            videoEffects += OverlayEffect(listOf<TextureOverlay>(textOverlay))
        }

        val editedVideo = EditedMediaItem.Builder(baseMediaItem)
            .setRemoveAudio(req.muteAudio)
            .setEffects(Effects(audioProcessors, videoEffects))
            .build()

        val composition = if (bgAudioAsset != null) {
            val videoSeq = EditedMediaItemSequence.Builder(editedVideo)
                .setIsLooping(false)
                .build()
            val bgAudioItem = EditedMediaItem.Builder(MediaItem.fromUri(bgAudioAsset.uriString))
                .setRemoveVideo(true)
                .build()
            val audioSeq = EditedMediaItemSequence.Builder(bgAudioItem)
                .setIsLooping(true)
                .build()
            Composition.Builder(videoSeq, audioSeq).build()
        } else {
            val videoSeq = EditedMediaItemSequence.Builder(editedVideo).build()
            Composition.Builder(videoSeq).build()
        }

        // Media3 Transformer must run on a Looper thread (Main Looper)
        val mainHandler = Handler(Looper.getMainLooper())
        val exportOutcome: Pair<Boolean, String?> = withTimeoutOrNull(85_000L) {
            suspendCancellableCoroutine { cont ->
                mainHandler.post {
                    try {
                        val transformer = Transformer.Builder(context.applicationContext)
                            .addListener(object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    if (cont.isActive) cont.resume(true to null)
                                }

                                override fun onError(
                                    composition: Composition,
                                    exportResult: ExportResult,
                                    exportException: ExportException
                                ) {
                                    Log.e(TAG, "Media3 export failed: ${exportException.errorCodeName}", exportException)
                                    if (cont.isActive) {
                                        cont.resume(false to (exportException.message ?: exportException.errorCodeName))
                                    }
                                }
                            })
                            .build()
                        transformer.start(composition, outputFile.absolutePath)
                        cont.invokeOnCancellation {
                            mainHandler.post { runCatching { transformer.cancel() } }
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resume(false to (t.message ?: "Transformer init error"))
                    }
                }
            }
        } ?: (false to "Video rendering timed out after 85s")

        val (exportedOk, exportError) = exportOutcome
        if (!exportedOk || !outputFile.exists() || outputFile.length() <= 1024L) {
            runCatching { if (outputFile.exists()) outputFile.delete() }
            out.addProperty("status", "error")
            out.addProperty("verified", false)
            out.addProperty("message", "Video render fail hua Boss: ${exportError ?: "Empty output file"}")
            return@withContext out
        }

        // Verify output MP4 metadata cleanly with MediaMetadataRetriever & index into MediaStore
        var outDurationMs = 0L
        var outWidth = 0
        var outHeight = 0
        val retriever = MediaMetadataRetriever()
        runCatching {
            retriever.setDataSource(outputFile.absolutePath)
            outDurationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            outWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            outHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        }
        runCatching { retriever.release() }

        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(outputFile.absolutePath),
                arrayOf("video/mp4"),
                null
            )
        }

        val sizeKb = (outputFile.length() / 1024L).coerceAtLeast(1L)
        out.addProperty("status", "success")
        out.addProperty("verified", outWidth > 0 && outputFile.length() > 1024L)
        out.addProperty("source_name", sourceName)
        out.addProperty("output_path", outputFile.absolutePath)
        out.addProperty("file_size_bytes", outputFile.length())
        out.addProperty("duration_ms", outDurationMs)
        out.addProperty("resolution", "${outWidth}x${outHeight}")
        out.addProperty("muted", req.muteAudio)
        out.addProperty("speed", req.speed)
        if (req.overlayText.isNotBlank()) out.addProperty("overlay_text", req.overlayText.trim())
        if (bgAudioAsset != null) out.addProperty("background_audio", bgAudioAsset.displayName)
        out.addProperty(
            "message",
            "Video Studio render complete ho gaya Boss! Output saved: ${outputFile.name} (${outDurationMs / 1000.0}s, ${outWidth}x${outHeight}, ${sizeKb} KB) at ${outputFile.absolutePath}"
        )
        return@withContext out
    }

    fun formatVideosAsJsonArray(videos: List<DeviceMediaAsset>): JsonArray = JsonArray().apply {
        for (v in videos) {
            add(JsonObject().apply {
                addProperty("name", v.displayName)
                addProperty("duration_ms", v.durationMs)
                addProperty("size_kb", (v.sizeBytes / 1024L).coerceAtLeast(1L))
                if (v.filePath.isNotBlank()) addProperty("path", v.filePath)
                addProperty("uri", v.uriString)
            })
        }
    }
}
