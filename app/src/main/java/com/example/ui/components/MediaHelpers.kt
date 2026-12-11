package com.example.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.example.R
import com.example.model.ChatAttachment
import com.example.model.ChatAttachmentMeta
import com.example.model.GroundingSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class PreviewImagePayload(
    val title: String,
    val localPath: String? = null,
    val base64Data: String = ""
)

object MediaAttachmentHelper {

    private const val INLINE_MAX_BYTES = 3_500_000

    fun createCameraTempTarget(context: Context): Pair<Uri, File> {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "photo_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return uri to file
    }

    suspend fun readAttachmentFromUri(
        context: Context,
        uri: Uri,
        forceImage: Boolean = false
    ): ChatAttachment? = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val rawMime = resolver.getType(uri) ?: if (forceImage) "image/jpeg" else "application/octet-stream"
            val isVideo = rawMime.startsWith("video/", ignoreCase = true)
            val isAudio = rawMime.startsWith("audio/", ignoreCase = true)
            val isImg = (forceImage && !isVideo) || rawMime.startsWith("image/", ignoreCase = true)

            val rawName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: when {
                isVideo -> "video_${System.currentTimeMillis()}.mp4"
                isAudio -> "audio_${System.currentTimeMillis()}.m4a"
                isImg -> "image_${System.currentTimeMillis()}.jpg"
                else -> "attachment.txt"
            }

            val mediaDir = File(context.filesDir, "chat_media").apply { mkdirs() }
            val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val destFile = File(mediaDir, "${UUID.randomUUID()}_$safeName")

            resolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 32_768)
                }
            } ?: return@runCatching null

            val fileSize = destFile.length()
            if (fileSize <= 0L) {
                destFile.delete()
                return@runCatching null
            }

            val base64 = when {
                isVideo -> "" // Videos stream directly from localPath via Gemini Files API
                isImg -> encodeImageForApi(destFile)
                fileSize <= INLINE_MAX_BYTES -> Base64.encodeToString(destFile.readBytes(), Base64.NO_WRAP)
                else -> ""
            }

            ChatAttachment(
                fileName = rawName,
                mimeType = if (isImg && base64.isNotEmpty() && !rawMime.contains("png", ignoreCase = true)) {
                    "image/jpeg"
                } else {
                    rawMime
                },
                base64Data = base64,
                isImage = isImg,
                isVideo = isVideo,
                isAudio = isAudio,
                localPath = destFile.absolutePath,
                sizeBytes = fileSize
            )
        }.getOrNull()
    }

    suspend fun readCapturedCameraFile(
        context: Context,
        sourceFile: File
    ): ChatAttachment? = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceFile.exists() || sourceFile.length() <= 0L) return@runCatching null
            val mediaDir = File(context.filesDir, "chat_media").apply { mkdirs() }
            val fileName = "camera_${System.currentTimeMillis()}.jpg"
            val destFile = File(mediaDir, "${UUID.randomUUID()}_$fileName")
            sourceFile.copyTo(destFile, overwrite = true)
            sourceFile.delete()

            val b64 = encodeImageForApi(destFile)
            ChatAttachment(
                fileName = fileName,
                mimeType = "image/jpeg",
                base64Data = b64,
                isImage = true,
                isVideo = false,
                isAudio = false,
                localPath = destFile.absolutePath,
                sizeBytes = destFile.length()
            )
        }.getOrNull()
    }

    private fun encodeImageForApi(file: File): String {
        val rawSize = file.length()
        if (rawSize <= 1_800_000L) {
            val raw = file.readBytes()
            return Base64.encodeToString(raw, Base64.NO_WRAP)
        }
        // Downscale large camera photos cleanly to fit fast requests & avoid OOM
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sampleSize = 1
        while ((bounds.outWidth / sampleSize) > 2048 || (bounds.outHeight / sampleSize) > 2048) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
        if (bmp != null) {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
            bmp.recycle()
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }
        return Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
    }

    fun loadThumbnailBitmap(
        localPath: String?,
        base64Data: String = "",
        isVideo: Boolean = false
    ): Bitmap? {
        if (isVideo && !localPath.isNullOrBlank()) {
            return runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(localPath)
                    retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally {
                    retriever.release()
                }
            }.getOrNull()
        }
        if (!localPath.isNullOrBlank() && File(localPath).exists()) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(localPath, bounds)
            var sample = 1
            while ((bounds.outWidth / sample) > 512 || (bounds.outHeight / sample) > 512) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            return runCatching { BitmapFactory.decodeFile(localPath, opts) }.getOrNull()
        }
        if (base64Data.isNotBlank()) {
            return runCatching {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
        return null
    }

    fun loadFullBitmap(localPath: String?, base64Data: String = ""): Bitmap? {
        if (!localPath.isNullOrBlank() && File(localPath).exists()) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(localPath, bounds)
            var sample = 1
            while ((bounds.outWidth / sample) > 2560 || (bounds.outHeight / sample) > 2560) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            return runCatching { BitmapFactory.decodeFile(localPath, opts) }.getOrNull()
        }
        if (base64Data.isNotBlank()) {
            return runCatching {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
        return null
    }

    fun saveExtractedImageToDisk(
        context: Context,
        fileNameHint: String,
        mimeType: String,
        dataUrlOrBase64: String = "",
        remoteUrl: String = ""
    ): ChatAttachmentMeta? {
        return runCatching {
            var resolvedMime = mimeType.ifBlank { "image/png" }
            val bytes: ByteArray? = when {
                dataUrlOrBase64.isNotBlank() -> {
                    val trimmed = dataUrlOrBase64.trim()
                    val payload = if (trimmed.startsWith("data:", ignoreCase = true)) {
                        val header = trimmed.substringAfter("data:").substringBefore(",", "")
                        val headerMime = header.substringBefore(";").trim()
                        if (headerMime.startsWith("image/", ignoreCase = true)) {
                            resolvedMime = headerMime
                        }
                        trimmed.substringAfter(",", "")
                    } else {
                        trimmed
                    }
                    if (payload.isNotBlank()) Base64.decode(payload, Base64.DEFAULT) else null
                }
                remoteUrl.startsWith("http://", ignoreCase = true) ||
                    remoteUrl.startsWith("https://", ignoreCase = true) -> {
                    val conn = com.example.ui.webview.TaskNetworkRouter
                        .openConnectionPreferringVpn(java.net.URL(remoteUrl))
                        .apply {
                            connectTimeout = 10_000
                            readTimeout = 15_000
                        }
                    try {
                        if (conn.responseCode in 200..299) {
                            conn.contentType?.substringBefore(";")?.trim()
                                ?.takeIf { it.startsWith("image/", ignoreCase = true) }
                                ?.let { resolvedMime = it }
                            conn.inputStream.use { it.readBytes() }
                        } else null
                    } finally {
                        conn.disconnect()
                    }
                }
                else -> null
            }
            if (bytes == null || bytes.isEmpty()) return@runCatching null

            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val shortHash = digest.take(8).joinToString("") { "%02x".format(it) }
            val ext = when {
                resolvedMime.contains("jpeg", ignoreCase = true) || resolvedMime.contains("jpg", ignoreCase = true) -> "jpg"
                resolvedMime.contains("webp", ignoreCase = true) -> "webp"
                else -> "png"
            }
            val mediaDir = File(context.filesDir, "chat_media").apply { mkdirs() }
            val destFile = File(mediaDir, "model_$shortHash.$ext")
            if (!destFile.exists() || destFile.length() != bytes.size.toLong()) {
                destFile.writeBytes(bytes)
            }
            val cleanName = fileNameHint.ifBlank { "crop_$shortHash.$ext" }
            ChatAttachmentMeta(
                fileName = cleanName,
                mimeType = resolvedMime,
                localPath = destFile.absolutePath,
                isImage = true,
                isVideo = false,
                isAudio = false
            )
        }.getOrNull()
    }
}

class AudioRecorderController(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null

    fun startRecording(): Boolean {
        stopAndReleaseOnly()
        return runCatching {
            val dir = File(context.filesDir, "chat_media").apply { mkdirs() }
            val file = File(dir, "voice_${System.currentTimeMillis()}.m4a")
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mr.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(96_000)
                setAudioSamplingRate(44_100)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            recorder = mr
            outputFile = file
            true
        }.getOrElse {
            outputFile?.delete()
            outputFile = null
            stopAndReleaseOnly()
            false
        }
    }

    suspend fun stopAndCreateAttachment(): ChatAttachment? = withContext(Dispatchers.IO) {
        val file = outputFile ?: return@withContext null
        runCatching {
            recorder?.stop()
        }
        stopAndReleaseOnly()
        outputFile = null

        if (!file.exists() || file.length() <= 0L) {
            file.delete()
            return@withContext null
        }

        val b64 = if (file.length() <= 3_500_000L) {
            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        } else {
            ""
        }

        ChatAttachment(
            fileName = file.name,
            mimeType = "audio/mp4",
            base64Data = b64,
            isImage = false,
            isVideo = false,
            isAudio = true,
            localPath = file.absolutePath,
            sizeBytes = file.length()
        )
    }

    fun cancelRecording() {
        stopAndReleaseOnly()
        outputFile?.delete()
        outputFile = null
    }

    private fun stopAndReleaseOnly() {
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        recorder = null
    }
}

@Composable
fun rememberAttachmentThumbnail(
    localPath: String?,
    base64Data: String = "",
    isVideo: Boolean = false
): ImageBitmap? {
    val bmp by produceState<ImageBitmap?>(initialValue = null, localPath, base64Data, isVideo) {
        value = withContext(Dispatchers.IO) {
            MediaAttachmentHelper.loadThumbnailBitmap(localPath, base64Data, isVideo)?.asImageBitmap()
        }
    }
    return bmp
}

@Composable
fun rememberHighResImageBitmap(
    localPath: String?,
    base64Data: String = ""
): ImageBitmap? {
    val bmp by produceState<ImageBitmap?>(initialValue = null, localPath, base64Data) {
        value = withContext(Dispatchers.IO) {
            MediaAttachmentHelper.loadFullBitmap(localPath, base64Data)?.asImageBitmap()
        }
    }
    return bmp
}

@Composable
fun MediaImagePreviewDialog(
    payload: PreviewImagePayload,
    onDismiss: () -> Unit
) {
    val fullImage by produceState<ImageBitmap?>(initialValue = null, payload.localPath, payload.base64Data) {
        value = withContext(Dispatchers.IO) {
            MediaAttachmentHelper.loadFullBitmap(payload.localPath, payload.base64Data)?.asImageBitmap()
        }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
        scale = nextScale
        offset = if (nextScale > 1.01f) {
            offset + panChange
        } else {
            Offset.Zero
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.96f))
                .testTag("media_image_preview_dialog")
        ) {
            val img = fullImage
            if (img != null) {
                Image(
                    bitmap = img,
                    contentDescription = payload.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.2f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        scale = 2.4f
                                    }
                                }
                            )
                        }
                        .transformable(state = transformState)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                )
            } else {
                Text(
                    text = payload.title,
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color.Black.copy(alpha = 0.6f)
                ) {
                    Text(
                        text = payload.title,
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }

                Surface(
                    onClick = onDismiss,
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.65f)
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("preview_dialog_close")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ThinkingDisclosureCard(
    thinkingText: String,
    isStreaming: Boolean,
    onCopy: (String) -> Unit,
    attachments: List<ChatAttachmentMeta> = emptyList(),
    onPreviewImage: ((PreviewImagePayload) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var expanded by rememberSaveable { mutableStateOf(true) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .testTag("thinking_disclosure_card")
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isStreaming) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Psychology,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.thinking_drawer_label),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    GeminiFormattedResponse(
                        text = thinkingText,
                        isError = false,
                        onCopyCode = onCopy,
                        attachments = attachments,
                        onPreviewImage = onPreviewImage
                    )
                }
            }
        }
    }
}

@Composable
fun GroundingSourcesRow(
    queries: List<String>,
    sources: List<GroundingSource>,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (queries.isEmpty() && sources.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (queries.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
                queries.forEach { q ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        Text(
                            text = q,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        if (sources.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.sources_header_label) + ":",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                sources.forEach { src ->
                    Surface(
                        onClick = { onOpenUrl(src.url) },
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = if (src.isUrlContext) Icons.Rounded.Language else Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = src.title,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.width(140.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
