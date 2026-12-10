package com.example.ui.webview

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.R
import com.example.export.ExportedDocument
import com.example.export.OfficeExportEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

private class BlobDownloadBridge(
    private val onBlobReady: (fileName: String, mimeType: String, bytes: ByteArray) -> Unit,
    private val onHttpDownloadRequested: (url: String, fileName: String) -> Unit,
    private val onBridgeError: () -> Unit
) {
    private data class ChunkedTransfer(
        val fileName: String,
        val mimeType: String,
        val buffer: StringBuilder = StringBuilder()
    )

    private val chunkTransfers = ConcurrentHashMap<String, ChunkedTransfer>()

    @JavascriptInterface
    fun saveBlob(dataUrl: String, fileName: String, mimeType: String) {
        val decoded = decodeDataUrlBytes(dataUrl)
        if (decoded == null) {
            onBridgeError()
            return
        }
        val resolvedMime = resolveMimeType(fileName, mimeType, dataUrl)
        val safeName = sanitizeFileName(fileName, resolvedMime)
        onBlobReady(safeName, resolvedMime, decoded)
    }

    @JavascriptInterface
    fun savePlainText(text: String, fileName: String, mimeType: String) {
        val resolvedMime = resolveMimeType(fileName, mimeType.ifBlank { "text/plain" }, null)
        val safeName = sanitizeFileName(fileName, resolvedMime)
        onBlobReady(safeName, resolvedMime, text.toByteArray(Charsets.UTF_8))
    }

    @JavascriptInterface
    fun beginBlobTransfer(id: String, fileName: String, mimeType: String) {
        chunkTransfers[id] = ChunkedTransfer(fileName = fileName, mimeType = mimeType)
    }

    @JavascriptInterface
    fun appendBlobChunk(id: String, chunk: String) {
        chunkTransfers[id]?.buffer?.append(chunk)
    }

    @JavascriptInterface
    fun finishBlobTransfer(id: String) {
        val transfer = chunkTransfers.remove(id)
        if (transfer == null) {
            onBridgeError()
            return
        }
        saveBlob(transfer.buffer.toString(), transfer.fileName, transfer.mimeType)
    }

    @JavascriptInterface
    fun downloadHttpUrl(url: String, fileName: String) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            onHttpDownloadRequested(url, fileName)
        }
    }

    @JavascriptInterface
    fun notifyError() {
        onBridgeError()
    }
}

private class AndroidAgentBridge(
    private val onDocumentExport: (ExportedDocument) -> Unit,
    private val onFetchWikiImage: (query: String, reqId: String) -> Unit,
    private val onBridgeError: () -> Unit
) {
    @JavascriptInterface
    fun fetchWikiImage(query: String, reqId: String) {
        if (reqId.isBlank()) return
        onFetchWikiImage(query, reqId)
    }

    @JavascriptInterface
    fun saveAndOpenPptx(fileName: String, base64: String) {
        val clean = base64.substringAfter(",").replace(Regex("\\s+"), "")
        val bytes = runCatching { Base64.decode(clean, Base64.DEFAULT) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            onBridgeError()
            return
        }
        val safeName = sanitizeFileName(fileName.ifBlank { "presentation.pptx" }, OfficeExportEngine.MIME_PPTX)
        onDocumentExport(ExportedDocument(safeName, OfficeExportEngine.MIME_PPTX, bytes))
    }

    @JavascriptInterface
    fun exportSlidesJson(json: String) {
        val doc = OfficeExportEngine.buildPptxFromJson(json)
        if (doc != null) onDocumentExport(doc) else onBridgeError()
    }

    @JavascriptInterface
    fun exportExcelJson(json: String) {
        val doc = OfficeExportEngine.buildXlsxFromJson(json)
        if (doc != null) onDocumentExport(doc) else onBridgeError()
    }

    @JavascriptInterface
    fun exportCsvJson(json: String) {
        val doc = OfficeExportEngine.buildCsvFromJson(json)
        if (doc != null) onDocumentExport(doc) else onBridgeError()
    }

    @JavascriptInterface
    fun exportWordJson(json: String) {
        val doc = OfficeExportEngine.buildWordFromJson(json)
        if (doc != null) onDocumentExport(doc) else onBridgeError()
    }

    @JavascriptInterface
    fun exportCalendarJson(json: String) {
        val doc = OfficeExportEngine.buildCalendarIcsFromJson(json)
        if (doc != null) onDocumentExport(doc) else onBridgeError()
    }

    @JavascriptInterface
    fun exportTasksMarkdownJson(json: String) {
        val doc = OfficeExportEngine.buildTasksMarkdownFromJson(json)
        if (doc != null) onDocumentExport(doc) else onBridgeError()
    }

    @JavascriptInterface
    fun saveAndOpenSvg(fileName: String, svgText: String) {
        if (svgText.isBlank()) {
            onBridgeError()
            return
        }
        val safeName = sanitizeFileName(fileName.ifBlank { "mindmap.svg" }, OfficeExportEngine.MIME_SVG)
        onDocumentExport(
            ExportedDocument(
                fileName = safeName,
                mimeType = OfficeExportEngine.MIME_SVG,
                bytes = svgText.toByteArray(Charsets.UTF_8)
            )
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun StudioWebViewPane(
    initialUrl: String,
    currentUrl: String,
    desktopMode: Boolean,
    textZoomPercent: Int,
    agentModulesEnabled: Boolean,
    hasError: Boolean,
    errorDescription: String?,
    controller: StudioWebViewController,
    onPageStarted: (url: String?, canBack: Boolean, canForward: Boolean) -> Unit,
    onPageProgress: (Int) -> Unit,
    onPageTitle: (String?) -> Unit,
    onPageFinished: (url: String?, title: String?, canBack: Boolean, canForward: Boolean) -> Unit,
    onHistoryUpdated: (url: String?, canBack: Boolean, canForward: Boolean) -> Unit,
    onPageError: (String?) -> Unit,
    onFindResults: (activeMatchOrdinal: Int, numberOfMatches: Int) -> Unit,
    onShowMessage: (String) -> Unit,
    onNavigationUrlDetected: (String) -> Unit = {},
    keepAliveInBackground: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val latestModulesEnabled by rememberUpdatedState(agentModulesEnabled)
    val latestKeepAlive by rememberUpdatedState(keepAliveInBackground)
    val latestOnNavigationUrlDetected by rememberUpdatedState(onNavigationUrlDetected)

    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var webViewSessionKey by remember { mutableIntStateOf(0) }
    var filePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val pendingMediaRequests = remember { mutableListOf<PermissionRequest>() }
    var isRequestingMediaPerms by remember { mutableStateOf(false) }
    var showMediaSettingsDialog by remember { mutableStateOf(false) }
    var pendingSafBytes by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
    var longPressedImageUrl by remember { mutableStateOf<String?>(null) }

    val singleFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val result = if (uri != null) arrayOf(uri) else null
        filePathCallback?.onReceiveValue(result)
        filePathCallback = null
    }

    val multiFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val result = if (uris.isNotEmpty()) uris.toTypedArray() else null
        filePathCallback?.onReceiveValue(result)
        filePathCallback = null
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        isRequestingMediaPerms = false
        val requests = pendingMediaRequests.toList()
        pendingMediaRequests.clear()

        val audioOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        val cameraOk = grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED

        var needsAudioPrompt = false
        var anyDenied = false

        requests.forEach { req ->
            val requested = req.resources.toSet()
            val grantedResources = mutableListOf<String>()

            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in requested) {
                if (audioOk) {
                    grantedResources += PermissionRequest.RESOURCE_AUDIO_CAPTURE
                } else {
                    needsAudioPrompt = true
                }
            }
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in requested) {
                if (cameraOk) {
                    grantedResources += PermissionRequest.RESOURCE_VIDEO_CAPTURE
                }
            }

            if (grantedResources.isNotEmpty()) {
                runCatching { req.grant(grantedResources.toTypedArray()) }
            } else {
                anyDenied = true
                runCatching { req.deny() }
            }
        }

        if (needsAudioPrompt || anyDenied) {
            showMediaSettingsDialog = true
            onShowMessage(context.getString(R.string.msg_media_denied))
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pending = pendingSafBytes
        pendingSafBytes = null
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri != null && pending != null) {
            val (name, bytes) = pending
            coroutineScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { stream ->
                            stream.write(bytes)
                        } != null
                    }.getOrDefault(false)
                }
                if (ok) {
                    onShowMessage(context.getString(R.string.msg_download_saved, name))
                } else {
                    onShowMessage(context.getString(R.string.msg_download_error))
                }
            }
        }
    }

    fun launchSaveDocumentPicker(fileName: String, mimeType: String, bytes: ByteArray) {
        pendingSafBytes = fileName to bytes
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType.ifBlank { "application/octet-stream" }
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        runCatching {
            createDocumentLauncher.launch(intent)
        }.onFailure {
            pendingSafBytes = null
            onShowMessage(context.getString(R.string.msg_download_error))
        }
    }

    fun handleBytesDownload(fileName: String, mimeType: String, bytes: ByteArray) {
        val safeMime = resolveMimeType(fileName, mimeType, null)
        val safeName = sanitizeFileName(fileName, safeMime)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            coroutineScope.launch {
                val savedUri = withContext(Dispatchers.IO) {
                    saveBytesToMediaStoreDownloads(context, safeName, safeMime, bytes)
                }
                if (savedUri != null) {
                    onShowMessage(context.getString(R.string.msg_download_saved, safeName))
                } else {
                    launchSaveDocumentPicker(safeName, safeMime, bytes)
                }
            }
        } else {
            launchSaveDocumentPicker(safeName, safeMime, bytes)
        }
    }

    fun saveAndOpenExportedDocument(doc: ExportedDocument) {
        val safeName = sanitizeFileName(doc.fileName, doc.mimeType)
        coroutineScope.launch {
            val (savedUri, shareUri) = withContext(Dispatchers.IO) {
                val mediaUri = saveBytesToMediaStoreDownloads(context, safeName, doc.mimeType, doc.bytes)
                val cacheUri = runCatching {
                    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                    val file = File(dir, safeName)
                    file.writeBytes(doc.bytes)
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
                mediaUri to cacheUri
            }
            val openUri = shareUri ?: savedUri
            if (openUri != null) {
                val opened = runCatching {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(openUri, doc.mimeType)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                }.isSuccess
                if (opened) {
                    if (savedUri != null) {
                        onShowMessage(context.getString(R.string.msg_download_saved, safeName))
                    }
                } else if (savedUri != null) {
                    onShowMessage(context.getString(R.string.msg_export_saved_no_viewer, safeName))
                } else {
                    launchSaveDocumentPicker(safeName, doc.mimeType, doc.bytes)
                }
            } else {
                launchSaveDocumentPicker(safeName, doc.mimeType, doc.bytes)
            }
        }
    }

    fun handleHttpDownload(
        url: String,
        suggestedFileName: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?
    ) {
        val resolvedName = if (!suggestedFileName.isNullOrBlank()) {
            sanitizeFileName(suggestedFileName, mimetype)
        } else {
            extractFileName(url, contentDisposition, mimetype)
        }
        val startedViaDm = enqueueSystemDownload(
            context = context,
            url = url,
            fileName = resolvedName,
            userAgent = userAgent,
            referer = currentUrl,
            mimetype = mimetype
        )
        if (startedViaDm) {
            onShowMessage(context.getString(R.string.msg_download_started, resolvedName))
            return
        }

        // Direct HTTP fallback with cookies if DownloadManager fails
        coroutineScope.launch {
            onShowMessage(context.getString(R.string.msg_download_started, resolvedName))
            val result = withContext(Dispatchers.IO) {
                downloadUrlToBytes(
                    url = url,
                    userAgent = userAgent,
                    referer = currentUrl
                )
            }
            if (result != null) {
                val (bytes, remoteMime) = result
                val finalMime = resolveMimeType(resolvedName, remoteMime ?: mimetype, null)
                handleBytesDownload(resolvedName, finalMime, bytes)
            } else {
                onShowMessage(context.getString(R.string.msg_download_error))
            }
        }
    }

    fun triggerWebViewBlobFetch(
        webView: WebView,
        url: String,
        suggestedName: String,
        mimeType: String?
    ) {
        val safeUrl = JSONObject.quote(url)
        val safeName = JSONObject.quote(suggestedName)
        val safeMime = JSONObject.quote(mimeType ?: "application/octet-stream")
        webView.evaluateJavascript(
            """
            (function() {
              try {
                if (window.__studioSentUrls && window.__studioSentUrls.has($safeUrl)) {
                  return;
                }
                if (typeof window.__studioReadAndSendBlob === 'function') {
                  window.__studioReadAndSendBlob($safeUrl, $safeName, $safeMime, true);
                  return;
                }
                var customName = (window.__studioDownloadNames && window.__studioDownloadNames.get($safeUrl)) || $safeName;
                var cached = window.__studioBlobCache && window.__studioBlobCache.get($safeUrl);
                var promise = cached ? Promise.resolve(cached) : fetch($safeUrl).then(function(r) {
                  if (!r.ok) throw new Error('fetch_failed');
                  return r.blob();
                });
                promise.then(function(blob) {
                  var reader = new FileReader();
                  reader.onloadend = function() {
                    if (reader.result && window.StudioBlobBridge) {
                      window.StudioBlobBridge.saveBlob(reader.result, customName, blob.type || $safeMime);
                    } else if (window.StudioBlobBridge) {
                      window.StudioBlobBridge.notifyError();
                    }
                  };
                  reader.onerror = function() {
                    if (window.StudioBlobBridge) window.StudioBlobBridge.notifyError();
                  };
                  reader.readAsDataURL(blob);
                }).catch(function() {
                  if (window.StudioBlobBridge) window.StudioBlobBridge.notifyError();
                });
              } catch (e) {
                if (window.StudioBlobBridge) window.StudioBlobBridge.notifyError();
              }
            })();
            """.trimIndent(),
            null
        )
    }

    DisposableEffect(lifecycleOwner, webViewInstance) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> webViewInstance?.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    if (!latestKeepAlive) {
                        webViewInstance?.onPause()
                    }
                    CookieManager.getInstance().flush()
                }
                Lifecycle.Event.ON_STOP -> {
                    CookieManager.getInstance().flush()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            CookieManager.getInstance().flush()
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        key(webViewSessionKey) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("studio_webview"),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )

                        val targetWebView = this
                        CookieManager.getInstance().apply {
                            setAcceptCookie(true)
                            setAcceptThirdPartyCookies(targetWebView, true)
                        }

                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            allowContentAccess = true
                            allowFileAccess = false
                            mediaPlaybackRequiresUserGesture = false
                            useWideViewPort = true
                            loadWithOverviewMode = desktopMode
                            builtInZoomControls = true
                            displayZoomControls = false
                            setSupportZoom(true)
                            javaScriptCanOpenWindowsAutomatically = true
                            setSupportMultipleWindows(false)
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            cacheMode = WebSettings.LOAD_DEFAULT
                        }

                        addJavascriptInterface(
                            BlobDownloadBridge(
                                onBlobReady = { fileName, mimeType, bytes ->
                                    post { handleBytesDownload(fileName, mimeType, bytes) }
                                },
                                onHttpDownloadRequested = { url, fileName ->
                                    post {
                                        handleHttpDownload(
                                            url = url,
                                            suggestedFileName = fileName.ifBlank { null },
                                            userAgent = settings.userAgentString,
                                            contentDisposition = null,
                                            mimetype = null
                                        )
                                    }
                                },
                                onBridgeError = {
                                    post { onShowMessage(ctx.getString(R.string.msg_download_error)) }
                                }
                            ),
                            "StudioBlobBridge"
                        )

                        addJavascriptInterface(
                            AndroidAgentBridge(
                                onDocumentExport = { doc ->
                                    post { saveAndOpenExportedDocument(doc) }
                                },
                                onFetchWikiImage = { query, reqId ->
                                    coroutineScope.launch(Dispatchers.IO) {
                                        val dataUrl = fetchWikipediaThumbnailDataUrl(query)
                                        withContext(Dispatchers.Main) {
                                            targetWebView.evaluateJavascript(
                                                "window.__onWikiImage && window.__onWikiImage(${JSONObject.quote(reqId)}, ${JSONObject.quote(dataUrl)});",
                                                null
                                            )
                                        }
                                    }
                                },
                                onBridgeError = {
                                    post { onShowMessage(ctx.getString(R.string.msg_download_error)) }
                                }
                            ),
                            "AndroidAgent"
                        )

                        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            WebViewCompat.addDocumentStartJavaScript(
                                this,
                                DOWNLOAD_HOOK_JS,
                                setOf("*")
                            )
                            WebViewCompat.addDocumentStartJavaScript(
                                this,
                                WORKSPACE_UX_JS,
                                setOf("*")
                            )
                            WebViewCompat.addDocumentStartJavaScript(
                                this,
                                AI_AGENT_MODULES_JS,
                                setOf("*")
                            )
                        }

                        setOnLongClickListener { view ->
                            val hit = (view as? WebView)?.hitTestResult
                            val type = hit?.type
                            val extra = hit?.extra
                            if (!extra.isNullOrBlank() &&
                                (type == WebView.HitTestResult.IMAGE_TYPE ||
                                    type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE)
                            ) {
                                longPressedImageUrl = extra
                                true
                            } else {
                                false
                            }
                        }

                        setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
                            if (isDoneCounting) {
                                onFindResults(activeMatchOrdinal, numberOfMatches)
                            }
                        }

                        setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                            val suggestedName = extractFileName(url, contentDisposition, mimetype)
                            when {
                                url.startsWith("data:") -> {
                                    val bytes = decodeDataUrlBytes(url)
                                    val resolvedMime = resolveMimeType(suggestedName, mimetype, url)
                                    if (bytes != null) {
                                        handleBytesDownload(
                                            sanitizeFileName(suggestedName, resolvedMime),
                                            resolvedMime,
                                            bytes
                                        )
                                    } else {
                                        onShowMessage(ctx.getString(R.string.msg_download_error))
                                    }
                                }
                                url.startsWith("blob:") -> {
                                    triggerWebViewBlobFetch(this, url, suggestedName, mimetype)
                                }
                                else -> {
                                    handleHttpDownload(
                                        url = url,
                                        suggestedFileName = null,
                                        userAgent = userAgent,
                                        contentDisposition = contentDisposition,
                                        mimetype = mimetype
                                    )
                                }
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                onPageProgress(newProgress)
                            }

                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                onPageTitle(title)
                            }

                            override fun onPermissionRequest(request: PermissionRequest?) {
                                if (request == null) return
                                val originHost = request.origin?.host?.lowercase().orEmpty()
                                val isOpaqueOrigin = originHost.isBlank() || originHost == "null"
                                if (!isOpaqueOrigin && !isInternalWorkspaceHost(originHost)) {
                                    runCatching { request.deny() }
                                    return
                                }

                                val requested = request.resources.toSet()
                                val missingAndroidPerms = mutableListOf<String>()
                                val alreadyGrantedResources = mutableListOf<String>()

                                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in requested) {
                                    val hasAudio = ContextCompat.checkSelfPermission(
                                        ctx,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (hasAudio) {
                                        alreadyGrantedResources += PermissionRequest.RESOURCE_AUDIO_CAPTURE
                                    } else {
                                        missingAndroidPerms += Manifest.permission.RECORD_AUDIO
                                    }
                                }

                                if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in requested) {
                                    val hasCamera = ContextCompat.checkSelfPermission(
                                        ctx,
                                        Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (hasCamera) {
                                        alreadyGrantedResources += PermissionRequest.RESOURCE_VIDEO_CAPTURE
                                    } else {
                                        missingAndroidPerms += Manifest.permission.CAMERA
                                    }
                                }

                                if (missingAndroidPerms.isNotEmpty()) {
                                    post {
                                        pendingMediaRequests += request
                                        if (!isRequestingMediaPerms) {
                                            isRequestingMediaPerms = true
                                            mediaPermissionLauncher.launch(missingAndroidPerms.toTypedArray())
                                        }
                                    }
                                } else if (alreadyGrantedResources.isNotEmpty()) {
                                    runCatching { request.grant(alreadyGrantedResources.toTypedArray()) }
                                } else {
                                    runCatching { request.deny() }
                                }
                            }

                            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                                if (request != null) {
                                    pendingMediaRequests.remove(request)
                                }
                            }

                            override fun onShowFileChooser(
                                webView: WebView?,
                                callback: ValueCallback<Array<Uri>>?,
                                fileChooserParams: FileChooserParams?
                            ): Boolean {
                                filePathCallback?.onReceiveValue(null)
                                filePathCallback = callback

                                val rawTypes = fileChooserParams?.acceptTypes.orEmpty()
                                val resolvedMimes = rawTypes
                                    .flatMap { it.split(",") }
                                    .map { it.trim() }
                                    .filter { it.isNotBlank() }
                                    .mapNotNull { token ->
                                        when {
                                            token.contains("/") -> token
                                            token.startsWith(".") ->
                                                MimeTypeMap.getSingleton()
                                                    .getMimeTypeFromExtension(token.removePrefix(".").lowercase())
                                            else -> null
                                        }
                                    }
                                    .distinct()
                                val mimeFilter = if (resolvedMimes.isEmpty() || resolvedMimes.any { it == "*/*" }) {
                                    arrayOf("*/*")
                                } else {
                                    resolvedMimes.toTypedArray()
                                }
                                val isMultiple =
                                    fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                                return runCatching {
                                    if (isMultiple) {
                                        multiFileLauncher.launch(mimeFilter)
                                    } else {
                                        singleFileLauncher.launch(mimeFilter)
                                    }
                                    true
                                }.getOrElse {
                                    filePathCallback?.onReceiveValue(null)
                                    filePathCallback = null
                                    false
                                }
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                view?.evaluateJavascript(DOWNLOAD_HOOK_JS, null)
                                view?.evaluateJavascript(WORKSPACE_UX_JS, null)
                                view?.evaluateJavascript(AI_AGENT_MODULES_JS, null)
                                view?.evaluateJavascript(
                                    "if (window.__setStudioAgentModulesEnabled) window.__setStudioAgentModulesEnabled($latestModulesEnabled);",
                                    null
                                )
                                onPageStarted(url, view?.canGoBack() == true, view?.canGoForward() == true)
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                CookieManager.getInstance().flush()
                                PlaygroundWebBridge.extractGoogleAuthUser(url)?.let { rawAuth ->
                                    if (PlaygroundWebBridge.isAiStudioUrl(url)) {
                                        controller.bootedGoogleAuthUser = PlaygroundWebBridge.normalizeAuthUserValue(rawAuth)
                                    }
                                }
                                view?.evaluateJavascript(DOWNLOAD_HOOK_JS, null)
                                view?.evaluateJavascript(WORKSPACE_UX_JS, null)
                                view?.evaluateJavascript(AI_AGENT_MODULES_JS, null)
                                view?.evaluateJavascript(
                                    "if (window.__setStudioAgentModulesEnabled) window.__setStudioAgentModulesEnabled($latestModulesEnabled);" +
                                        "window.__studioBootedAuthUser = ${JSONObject.quote(controller.bootedGoogleAuthUser)};",
                                    null
                                )
                                onPageFinished(
                                    url,
                                    view?.title,
                                    view?.canGoBack() == true,
                                    view?.canGoForward() == true
                                )
                            }

                            override fun doUpdateVisitedHistory(
                                view: WebView?,
                                url: String?,
                                isReload: Boolean
                            ) {
                                view?.evaluateJavascript(DOWNLOAD_HOOK_JS, null)
                                view?.evaluateJavascript(WORKSPACE_UX_JS, null)
                                view?.evaluateJavascript(AI_AGENT_MODULES_JS, null)
                                view?.evaluateJavascript(
                                    "if (window.__setStudioAgentModulesEnabled) window.__setStudioAgentModulesEnabled($latestModulesEnabled);",
                                    null
                                )
                                onHistoryUpdated(
                                    url,
                                    view?.canGoBack() == true,
                                    view?.canGoForward() == true
                                )
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request?.isForMainFrame == true) {
                                    val code = error?.errorCode
                                    val desc = error?.description?.toString().orEmpty()
                                    val isFatalNetworkError = code == ERROR_HOST_LOOKUP ||
                                        code == ERROR_CONNECT ||
                                        code == ERROR_TIMEOUT ||
                                        code == ERROR_IO ||
                                        code == ERROR_PROXY_AUTHENTICATION ||
                                        code == ERROR_FAILED_SSL_HANDSHAKE
                                    if (isFatalNetworkError) {
                                        onPageError(desc.ifBlank { null })
                                    }
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                (view?.parent as? ViewGroup)?.removeView(view)
                                view?.destroy()
                                webViewInstance = null
                                webViewSessionKey += 1
                                onShowMessage(ctx.getString(R.string.msg_webview_restarted))
                                return true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val uri = request?.url ?: return false
                                val scheme = uri.scheme?.lowercase() ?: return false

                                if (scheme == "about" || scheme == "data" || scheme == "blob" || scheme == "javascript") {
                                    return false
                                }

                                if (scheme == "http" || scheme == "https") {
                                    val host = uri.host?.lowercase().orEmpty()
                                    if (isInternalWorkspaceHost(host) || looksLikeDownloadRequest(uri)) {
                                        if (isInternalWorkspaceHost(host)) {
                                            latestOnNavigationUrlDetected(uri.toString())
                                        }
                                        return false
                                    }
                                    openInExternalBrowser(ctx, uri)
                                    return true
                                }

                                if (scheme == "intent") {
                                    runCatching {
                                        val intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                                        ctx.startActivity(intent)
                                    }
                                    return true
                                }

                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                }
                                return true
                            }
                        }

                        controller.attach(this, desktopMode = desktopMode, textZoomPercent = textZoomPercent)
                        val rawTargetUrl = if (webViewSessionKey > 0 && currentUrl.isNotBlank()) {
                            currentUrl
                        } else {
                            initialUrl
                        }
                        val targetUrl = controller.resolveOutgoingUrl(rawTargetUrl)
                        if (PlaygroundWebBridge.isAiStudioUrl(targetUrl)) {
                            controller.bootedGoogleAuthUser = PlaygroundWebBridge.extractGoogleAuthUser(targetUrl)
                                ?.let(PlaygroundWebBridge::normalizeAuthUserValue)
                                ?: PlaygroundWebBridge.normalizeAuthUserValue(controller.preferredGoogleAuthUser)
                        }
                        loadUrl(targetUrl)
                        webViewInstance = this
                    }
                },
                update = { view ->
                    if (view.settings.textZoom != textZoomPercent) {
                        view.settings.textZoom = textZoomPercent
                    }
                    view.evaluateJavascript(
                        "if (window.__setStudioAgentModulesEnabled) window.__setStudioAgentModulesEnabled($agentModulesEnabled);",
                        null
                    )
                }
            )
        }

        longPressedImageUrl?.let { imageUrl ->
            AlertDialog(
                onDismissRequest = { longPressedImageUrl = null },
                title = { Text(stringResource(R.string.dialog_image_title)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            longPressedImageUrl = null
                            val wv = webViewInstance
                            when {
                                imageUrl.startsWith("data:") -> {
                                    val bytes = decodeDataUrlBytes(imageUrl)
                                    val mime = extractDataUrlMime(imageUrl) ?: "image/png"
                                    if (bytes != null) {
                                        handleBytesDownload(
                                            sanitizeFileName("image", mime),
                                            mime,
                                            bytes
                                        )
                                    } else {
                                        onShowMessage(context.getString(R.string.msg_download_error))
                                    }
                                }
                                imageUrl.startsWith("blob:") && wv != null -> {
                                    triggerWebViewBlobFetch(wv, imageUrl, "image.png", "image/png")
                                }
                                else -> {
                                    val name = extractFileName(imageUrl, null, "image/png")
                                    handleHttpDownload(
                                        url = imageUrl,
                                        suggestedFileName = name,
                                        userAgent = wv?.settings?.userAgentString,
                                        contentDisposition = null,
                                        mimetype = "image/*"
                                    )
                                }
                            }
                        }
                    ) {
                        Text(stringResource(R.string.action_save_image))
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(
                            onClick = {
                                longPressedImageUrl = null
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Image URL", imageUrl))
                                onShowMessage(context.getString(R.string.msg_copied))
                            }
                        ) {
                            Text(stringResource(R.string.action_copy_image_url))
                        }
                        TextButton(onClick = { longPressedImageUrl = null }) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                }
            )
        }

        if (showMediaSettingsDialog) {
            AlertDialog(
                onDismissRequest = { showMediaSettingsDialog = false },
                title = { Text(stringResource(R.string.dialog_media_perm_title)) },
                text = { Text(stringResource(R.string.dialog_media_perm_body)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showMediaSettingsDialog = false
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null)
                                    )
                                )
                            }
                        }
                    ) {
                        Text(stringResource(R.string.action_open_app_settings))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showMediaSettingsDialog = false }) {
                        Text(stringResource(R.string.action_close))
                    }
                }
            )
        }

        AnimatedVisibility(
            visible = hasError,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 420.dp)
                            .background(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = MaterialTheme.shapes.large
                            )
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.error_title),
                            style = MaterialTheme.typography.titleLarge,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = errorDescription?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.error_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    openInExternalBrowser(context, Uri.parse(currentUrl))
                                },
                                modifier = Modifier.testTag("error_open_browser_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.size(6.dp))
                                Text(stringResource(R.string.action_open_browser))
                            }
                            Button(
                                onClick = { controller.reload() },
                                modifier = Modifier.testTag("error_retry_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.size(6.dp))
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val WORKSPACE_UX_JS = """
(function() {
  if (window.__studioWorkspaceUxHooked) return;
  window.__studioWorkspaceUxHooked = true;

  // 1. Ensure navigator.permissions.query never pre-blocks microphone/camera before WebChromeClient runs
  try {
    if (navigator.permissions && typeof navigator.permissions.query === 'function') {
      var origPermQuery = navigator.permissions.query.bind(navigator.permissions);
      navigator.permissions.query = function(desc) {
        return origPermQuery(desc).then(function(status) {
          if (desc && (desc.name === 'microphone' || desc.name === 'camera') &&
              status && status.state === 'denied') {
            return {
              state: 'prompt',
              name: status.name || desc.name,
              onchange: null,
              addEventListener: function() {},
              removeEventListener: function() {},
              dispatchEvent: function() { return false; }
            };
          }
          return status;
        }).catch(function(err) {
          if (desc && (desc.name === 'microphone' || desc.name === 'camera')) {
            return {
              state: 'prompt',
              name: desc.name,
              onchange: null,
              addEventListener: function() {},
              removeEventListener: function() {},
              dispatchEvent: function() { return false; }
            };
          }
          throw err;
        });
      };
    }
  } catch (e) {}

  // 2. Suppress AI Studio's touch-triggered "RECENT" hover menu over "My apps"
  var host = (window.location && window.location.hostname || '').toLowerCase();
  if (host === 'aistudio.google.com' || host.endsWith('.aistudio.google.com')) {
    function isMyAppsTrigger(target) {
      if (!target || !target.closest) return false;
      var item = target.closest('a, button, [role="menuitem"], [role="listitem"], [role="link"], ms-nav-item');
      if (!item) return false;
      var inNav = !!item.closest('nav, aside, [role="navigation"], ms-nav, ms-sidenav, [class*="sidenav" i], [class*="sidebar" i], [class*="nav" i]');
      if (!inNav) return false;
      var href = (item.getAttribute && (item.getAttribute('href') || item.getAttribute('routerlink'))) || '';
      if (href === '/apps' || href.endsWith('/apps')) return true;
      var label = (item.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
      return label === 'my apps';
    }

    ['pointerenter', 'pointerover', 'mouseenter', 'mouseover'].forEach(function(evtName) {
      document.addEventListener(evtName, function(ev) {
        if (ev && isMyAppsTrigger(ev.target)) {
          ev.stopImmediatePropagation();
          ev.stopPropagation();
        }
      }, true);
    });

    function isRecentHoverOverlay(pane) {
      if (!pane || pane.nodeType !== 1) return false;
      var inOverlay = !!pane.closest('.cdk-overlay-container') || pane.getAttribute('role') === 'menu';
      if (!inOverlay) {
        var pos = window.getComputedStyle ? window.getComputedStyle(pane).position : '';
        if (pos !== 'fixed' && pos !== 'absolute') return false;
      }
      var nodes = pane.querySelectorAll('div, span, p, h1, h2, h3, h4');
      var limit = Math.min(nodes.length, 10);
      for (var i = 0; i < limit; i++) {
        var el = nodes[i];
        if (el.children.length === 0) {
          var txt = (el.textContent || '').trim().toUpperCase();
          if (txt === 'RECENT') return true;
        }
      }
      return false;
    }

    function suppressRecentOverlays(root) {
      if (!root || !root.querySelectorAll) return;
      var panes = [];
      if (root.matches && root.matches('.cdk-overlay-pane, [role="menu"], .mat-mdc-menu-panel, [class*="recent" i]')) {
        panes.push(root);
      }
      var found = root.querySelectorAll('.cdk-overlay-pane, [role="menu"], .mat-mdc-menu-panel, [class*="recent" i]');
      for (var i = 0; i < found.length; i++) panes.push(found[i]);

      for (var j = 0; j < panes.length; j++) {
        var pane = panes[j];
        if (isRecentHoverOverlay(pane)) {
          pane.style.setProperty('display', 'none', 'important');
          pane.style.setProperty('pointer-events', 'none', 'important');
          var box = pane.closest('.cdk-overlay-connected-position-bounding-box');
          if (box) {
            box.style.setProperty('pointer-events', 'none', 'important');
            box.style.setProperty('display', 'none', 'important');
          }
          var container = pane.closest('.cdk-overlay-container');
          if (container) {
            var backdrops = container.querySelectorAll('.cdk-overlay-transparent-backdrop');
            for (var k = 0; k < backdrops.length; k++) {
              backdrops[k].style.setProperty('pointer-events', 'none', 'important');
              backdrops[k].style.setProperty('display', 'none', 'important');
            }
          }
        }
      }
    }

    var observer = new MutationObserver(function(mutations) {
      for (var i = 0; i < mutations.length; i++) {
        var added = mutations[i].addedNodes;
        for (var j = 0; j < added.length; j++) {
          if (added[j] && added[j].nodeType === 1) {
            suppressRecentOverlays(added[j]);
          }
        }
      }
    });

    if (document.documentElement) {
      observer.observe(document.documentElement, { childList: true, subtree: true });
    } else {
      document.addEventListener('DOMContentLoaded', function() {
        observer.observe(document.documentElement, { childList: true, subtree: true });
      }, { once: true });
    }
  }

  // 3. Isolate text selection inside individual chat turns/blocks so dragging handles never selects the whole chat
  function ensureSelectionIsolationStyle() {
    var styleId = 'studio-dock-ux-style';
    if (document.getElementById(styleId)) return;
    var parent = document.head || document.documentElement;
    if (!parent) return;
    var style = document.createElement('style');
    style.id = styleId;
    style.textContent = [
      'html, body, ms-app, ms-chat-session, ms-chat-turn, ms-header, ms-nav, ms-sidenav, ms-toolbar,',
      '.chat-turn-container, .turn-footer, .actions-container, nav, aside, header, footer,',
      '[role="navigation"], [role="toolbar"], [role="menu"], [role="menuitem"], #ai-agent-dock {',
      '  -webkit-user-select: none !important;',
      '  user-select: none !important;',
      '}',
      'ms-text-chunk, ms-text-chunk *, ms-cmark-node, ms-cmark-node *, ms-thought-chunk, ms-thought-chunk *,',
      'ms-prompt-chunk .turn-content, ms-prompt-chunk .turn-content *, .user-prompt-container, .user-prompt-container *,',
      '.turn-content, .turn-content *, .markdown, .markdown *, .prose, .prose *,',
      '[data-message-id], [data-message-id] *, [class*="message-content" i], [class*="message-content" i] *,',
      '[class*="chat-message" i] p, [class*="chat-message" i] li, [class*="chat-message" i] pre, [class*="chat-message" i] code,',
      'main p, main li, main h1, main h2, main h3, main h4, main h5, main h6, main blockquote, main pre, main code, main td, main th,',
      'article p, article li, article h1, article h2, article h3, article h4, article blockquote, article pre, article code, article td, article th,',
      'pre, pre *, code, code *, .monaco-editor, .monaco-editor *, .cm-editor, .cm-editor *,',
      'textarea, input, [contenteditable="true"], [contenteditable="true"] * {',
      '  -webkit-user-select: text !important;',
      '  user-select: text !important;',
      '}',
      'button, button *, [role="button"], [role="button"] *, [role="toolbar"], [role="toolbar"] *,',
      '.actions-container, .actions-container *, .turn-footer, .turn-footer *, .mat-mdc-icon-button, .mat-mdc-icon-button *,',
      'svg, svg *, #ai-agent-dock, #ai-agent-dock * {',
      '  -webkit-user-select: none !important;',
      '  user-select: none !important;',
      '}'
    ].join('\n');
    parent.appendChild(style);
  }

  ensureSelectionIsolationStyle();
  if (!document.head) {
    document.addEventListener('DOMContentLoaded', ensureSelectionIsolationStyle, { once: true });
  }

  var turnSelector = 'ms-chat-turn, [data-message-id], [data-turn-role], .chat-turn-container, .turn-content, .prose, .markdown';
  var isClampingSelection = false;
  var lastAnchorTurn = null;
  var lastInsideRange = null;

  function toElement(node) {
    if (!node) return null;
    return node.nodeType === 1 ? node : node.parentElement;
  }

  document.addEventListener('selectionchange', function() {
    if (isClampingSelection) return;
    try {
      var sel = window.getSelection ? window.getSelection() : null;
      if (!sel || sel.rangeCount === 0) {
        lastAnchorTurn = null;
        lastInsideRange = null;
        return;
      }
      var range = sel.getRangeAt(0);
      if (!range || range.collapsed) {
        var collapsedEl = toElement(range && range.startContainer);
        lastAnchorTurn = collapsedEl && collapsedEl.closest ? collapsedEl.closest(turnSelector) : null;
        lastInsideRange = null;
        return;
      }
      var startEl = toElement(range.startContainer);
      var endEl = toElement(range.endContainer);
      if (startEl && startEl.closest && startEl.closest('textarea, input, [contenteditable="true"], #ai-agent-overlay')) {
        return;
      }
      var startTurn = startEl && startEl.closest ? startEl.closest(turnSelector) : null;
      var endTurn = endEl && endEl.closest ? endEl.closest(turnSelector) : null;
      var commonEl = toElement(range.commonAncestorContainer);
      var escapedToPageShell = !commonEl || commonEl === document.body || commonEl === document.documentElement ||
        (commonEl.tagName === 'MAIN' || commonEl.tagName === 'MS-APP' || commonEl.tagName === 'MS-CHAT-SESSION');

      if (startTurn && endTurn && startTurn === endTurn) {
        lastAnchorTurn = startTurn;
        lastInsideRange = range.cloneRange();
      } else if (lastAnchorTurn && lastInsideRange && (escapedToPageShell || startTurn !== endTurn)) {
        isClampingSelection = true;
        sel.removeAllRanges();
        sel.addRange(lastInsideRange);
        setTimeout(function() { isClampingSelection = false; }, 0);
      }
    } catch (e) {
      isClampingSelection = false;
    }
  });
})();
"""

private const val DOWNLOAD_HOOK_JS = """
(function() {
  if (window.__studioDownloadHooked) return;
  window.__studioDownloadHooked = true;
  window.__studioBlobCache = new Map();
  window.__studioDownloadNames = new Map();
  window.__studioSentUrls = new Set();

  var CHUNK_THRESHOLD = 180000;
  var CHUNK_SIZE = 160000;

  function cachePut(url, blob) {
    try {
      if (window.__studioBlobCache.size >= 40) {
        var firstKey = window.__studioBlobCache.keys().next().value;
        if (firstKey) window.__studioBlobCache.delete(firstKey);
      }
      window.__studioBlobCache.set(url, blob);
    } catch (e) {}
  }

  function hookUrlApi(urlApi) {
    if (!urlApi || urlApi.__studioWrapped) return;
    urlApi.__studioWrapped = true;
    if (typeof urlApi.createObjectURL === 'function') {
      var origCreate = urlApi.createObjectURL.bind(urlApi);
      urlApi.createObjectURL = function(obj) {
        var url = origCreate(obj);
        try {
          if (obj instanceof Blob) {
            cachePut(url, obj);
          }
        } catch (e) {}
        return url;
      };
    }
    if (typeof urlApi.revokeObjectURL === 'function') {
      var origRevoke = urlApi.revokeObjectURL.bind(urlApi);
      urlApi.revokeObjectURL = function(url) {
        setTimeout(function() {
          try {
            window.__studioBlobCache.delete(url);
            window.__studioDownloadNames.delete(url);
            origRevoke(url);
          } catch (e) {}
        }, 120000);
      };
    }
  }

  hookUrlApi(window.URL);
  if (window.webkitURL && window.webkitURL !== window.URL) {
    hookUrlApi(window.webkitURL);
  }

  function sendDataUrlToBridge(dataUrl, fileName, mimeType) {
    if (window.StudioBlobBridge) {
      if (dataUrl.length > CHUNK_THRESHOLD && typeof window.StudioBlobBridge.beginBlobTransfer === 'function') {
        var id = Date.now() + '_' + Math.random().toString(36).slice(2);
        window.StudioBlobBridge.beginBlobTransfer(id, fileName || '', mimeType || '');
        for (var i = 0; i < dataUrl.length; i += CHUNK_SIZE) {
          window.StudioBlobBridge.appendBlobChunk(id, dataUrl.slice(i, i + CHUNK_SIZE));
        }
        window.StudioBlobBridge.finishBlobTransfer(id);
      } else {
        window.StudioBlobBridge.saveBlob(dataUrl, fileName || '', mimeType || '');
      }
      return true;
    }
    if (window.top && window.top !== window) {
      window.top.postMessage({
        __studioDockMsg: true,
        kind: 'saveBlob',
        dataUrl: dataUrl,
        fileName: fileName || '',
        mimeType: mimeType || ''
      }, '*');
      return true;
    }
    return false;
  }

  function sendTextToBridge(text, fileName, mimeType) {
    if (window.StudioBlobBridge && typeof window.StudioBlobBridge.savePlainText === 'function') {
      window.StudioBlobBridge.savePlainText(text, fileName || '', mimeType || '');
      return true;
    }
    if (window.top && window.top !== window) {
      window.top.postMessage({
        __studioDockMsg: true,
        kind: 'saveText',
        text: text,
        fileName: fileName || '',
        mimeType: mimeType || ''
      }, '*');
      return true;
    }
    return false;
  }

  function sendHttpToBridge(url, fileName) {
    if (window.StudioBlobBridge) {
      window.StudioBlobBridge.downloadHttpUrl(url, fileName || '');
      return true;
    }
    if (window.top && window.top !== window) {
      window.top.postMessage({
        __studioDockMsg: true,
        kind: 'downloadHttpUrl',
        url: url,
        fileName: fileName || ''
      }, '*');
      return true;
    }
    return false;
  }

  function sendErrorToBridge() {
    if (window.StudioBlobBridge) {
      window.StudioBlobBridge.notifyError();
    } else if (window.top && window.top !== window) {
      window.top.postMessage({ __studioDockMsg: true, kind: 'notifyError' }, '*');
    }
  }

  function xhrGetBlob(url) {
    return new Promise(function(resolve, reject) {
      try {
        var xhr = new XMLHttpRequest();
        xhr.open('GET', url, true);
        xhr.responseType = 'blob';
        xhr.onload = function() {
          if ((xhr.status >= 200 && xhr.status < 300) || (xhr.status === 0 && xhr.response)) {
            resolve(xhr.response);
          } else {
            reject(new Error('xhr_status_' + xhr.status));
          }
        };
        xhr.onerror = function() { reject(new Error('xhr_error')); };
        xhr.send();
      } catch (e) {
        reject(e);
      }
    });
  }

  function arrayBufferToBase64(buffer) {
    var bytes = new Uint8Array(buffer);
    var binary = '';
    var chunkSize = 8192;
    for (var i = 0; i < bytes.length; i += chunkSize) {
      var slice = bytes.subarray(i, Math.min(i + chunkSize, bytes.length));
      binary += String.fromCharCode.apply(null, slice);
    }
    return btoa(binary);
  }

  function isLikelyText(mime, fileName) {
    var m = (mime || '').toLowerCase();
    var f = (fileName || '').toLowerCase();
    return /text|xml|svg|json|javascript|ecmascript|csv|markdown/.test(m) ||
      /\.(svg|xml|txt|html?|css|js|ts|jsx|tsx|json|md|csv|py|kt|java|yaml|yml|sh|sql)$/.test(f);
  }

  function readBlobAndSend(blob, fileName, fallbackMime) {
    var resolvedMime = (blob && blob.type) || fallbackMime || 'application/octet-stream';
    function fallbackBufferOrText() {
      if (typeof blob.arrayBuffer === 'function') {
        blob.arrayBuffer().then(function(buf) {
          var b64 = arrayBufferToBase64(buf);
          var dataUrl = 'data:' + resolvedMime + ';base64,' + b64;
          if (!sendDataUrlToBridge(dataUrl, fileName, resolvedMime)) {
            sendErrorToBridge();
          }
        }).catch(function() {
          if (typeof blob.text === 'function' && isLikelyText(resolvedMime, fileName)) {
            blob.text().then(function(txt) {
              if (!sendTextToBridge(txt, fileName, resolvedMime)) {
                sendErrorToBridge();
              }
            }).catch(sendErrorToBridge);
          } else {
            sendErrorToBridge();
          }
        });
      } else if (typeof blob.text === 'function' && isLikelyText(resolvedMime, fileName)) {
        blob.text().then(function(txt) {
          if (!sendTextToBridge(txt, fileName, resolvedMime)) {
            sendErrorToBridge();
          }
        }).catch(sendErrorToBridge);
      } else {
        sendErrorToBridge();
      }
    }

    try {
      var reader = new FileReader();
      reader.onloadend = function() {
        if (reader.result) {
          if (!sendDataUrlToBridge(reader.result, fileName, resolvedMime)) {
            sendErrorToBridge();
          }
        } else {
          fallbackBufferOrText();
        }
      };
      reader.onerror = function() {
        fallbackBufferOrText();
      };
      reader.readAsDataURL(blob);
    } catch (e) {
      fallbackBufferOrText();
    }
  }

  window.__studioReadAndSendBlob = function(url, suggestedName, fallbackMime, skipTopForward) {
    var resolvedName = (window.__studioDownloadNames && window.__studioDownloadNames.get(url)) || suggestedName || '';
    var cached = window.__studioBlobCache.get(url);
    var p = cached
      ? Promise.resolve(cached)
      : fetch(url).then(function(r) {
          if (!r.ok) throw new Error('fetch_failed');
          return r.blob();
        }).catch(function() {
          return xhrGetBlob(url);
        });

    p.then(function(blob) {
      if (!blob) throw new Error('empty_blob');
      readBlobAndSend(blob, resolvedName, fallbackMime || '');
    }).catch(function() {
      if (!skipTopForward && window.top && window.top !== window) {
        window.top.postMessage({
          __studioDockMsg: true,
          kind: 'fetchBlobInTop',
          url: url,
          fileName: resolvedName,
          mimeType: fallbackMime || ''
        }, '*');
      } else {
        sendErrorToBridge();
      }
    });
  };

  if (window === window.top) {
    window.addEventListener('message', function(ev) {
      var d = ev && ev.data;
      if (!d || d.__studioDockMsg !== true) return;
      if (d.kind === 'saveBlob' && d.dataUrl) {
        sendDataUrlToBridge(d.dataUrl, d.fileName || '', d.mimeType || '');
      } else if (d.kind === 'saveText' && typeof d.text === 'string') {
        sendTextToBridge(d.text, d.fileName || '', d.mimeType || '');
      } else if (d.kind === 'downloadHttpUrl' && d.url) {
        sendHttpToBridge(d.url, d.fileName || '');
      } else if (d.kind === 'fetchBlobInTop' && d.url) {
        window.__studioReadAndSendBlob(d.url, d.fileName || '', d.mimeType || '', true);
      } else if (d.kind === 'notifyError') {
        sendErrorToBridge();
      }
    });
  }

  function markUrlSent(url) {
    window.__studioSentUrls.add(url);
    setTimeout(function() { window.__studioSentUrls.delete(url); }, 1500);
  }

  function captureUrlDownload(href, filename) {
    if (!href) return false;
    if (href.startsWith('data:')) {
      if (window.__studioSentUrls.has(href)) return true;
      markUrlSent(href);
      return sendDataUrlToBridge(href, filename || '', '');
    }
    if (href.startsWith('blob:')) {
      if (filename) {
        window.__studioDownloadNames.set(href, filename);
      }
      if (window.__studioSentUrls.has(href)) return true;
      markUrlSent(href);
      window.__studioReadAndSendBlob(href, filename || '', '', false);
      return true;
    }
    return false;
  }

  function captureAnchor(anchor) {
    if (!anchor) return false;
    var href = anchor.href || anchor.getAttribute('href') || '';
    if (!href) return false;
    var hasDownload = anchor.hasAttribute('download');
    var filename = anchor.getAttribute('download') || '';

    if (hasDownload && (href.startsWith('http://') || href.startsWith('https://'))) {
      return sendHttpToBridge(href, filename);
    }

    if (href.startsWith('blob:') || href.startsWith('data:')) {
      return captureUrlDownload(href, filename);
    }
    return false;
  }

  document.addEventListener('click', function(ev) {
    var el = ev.target && ev.target.closest
      ? ev.target.closest('a[download], a[href^="blob:"], a[href^="data:"]')
      : null;
    if (el && captureAnchor(el)) {
      ev.preventDefault();
      ev.stopPropagation();
    }
  }, true);

  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function() {
    if (captureAnchor(this)) {
      return;
    }
    return origClick.apply(this, arguments);
  };

  var origDispatch = HTMLAnchorElement.prototype.dispatchEvent;
  HTMLAnchorElement.prototype.dispatchEvent = function(ev) {
    if (ev && ev.type === 'click' && captureAnchor(this)) {
      return false;
    }
    return origDispatch.apply(this, arguments);
  };

  if (typeof window.open === 'function') {
    var origOpen = window.open;
    window.open = function(url) {
      if (typeof url === 'string' && (url.startsWith('blob:') || url.startsWith('data:'))) {
        if (captureUrlDownload(url, '')) return null;
      }
      return origOpen.apply(window, arguments);
    };
  }
})();
"""

private fun extractDataUrlMime(dataUrl: String): String? {
    val header = dataUrl.removePrefix("data:").substringBefore(",", "")
    val mime = header.substringBefore(";").trim()
    return mime.takeIf { it.contains("/") }
}

private fun resolveMimeType(
    fileName: String,
    explicitMime: String?,
    dataUrl: String?
): String {
    val cleanExplicit = explicitMime
        ?.substringBefore(';')
        ?.trim()
        ?.takeIf { it.contains("/") && it != "application/octet-stream" }
    if (cleanExplicit != null) return cleanExplicit

    val fromDataUrl = dataUrl?.let { extractDataUrlMime(it) }
        ?.takeIf { it != "application/octet-stream" }
    if (fromDataUrl != null) return fromDataUrl

    val ext = fileName.substringAfterLast('.', "").lowercase()
    if (ext.isNotBlank() && ext != fileName.lowercase()) {
        val fromExt = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: fallbackMimeForExtension(ext)
        if (!fromExt.isNullOrBlank()) return fromExt
    }
    return explicitMime?.substringBefore(';')?.trim()?.takeIf { it.contains("/") }
        ?: "application/octet-stream"
}

private fun fallbackMimeForExtension(ext: String): String? = when (ext.lowercase()) {
    "pptx" -> OfficeExportEngine.MIME_PPTX
    "xlsx" -> OfficeExportEngine.MIME_XLSX
    "docx" -> OfficeExportEngine.MIME_DOCX
    "ics" -> OfficeExportEngine.MIME_ICS
    "svg" -> "image/svg+xml"
    "xml" -> "text/xml"
    "md", "markdown" -> "text/markdown"
    "json" -> "application/json"
    "csv" -> "text/csv"
    "py" -> "text/x-python"
    "kt", "kts" -> "text/x-kotlin"
    "js", "mjs" -> "application/javascript"
    "ts" -> "text/typescript"
    "yaml", "yml" -> "text/yaml"
    else -> null
}

private fun fallbackExtensionForMime(mimeType: String?): String? {
    val clean = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
    return MimeTypeMap.getSingleton().getExtensionFromMimeType(clean) ?: when (clean) {
        OfficeExportEngine.MIME_PPTX -> "pptx"
        OfficeExportEngine.MIME_XLSX -> "xlsx"
        OfficeExportEngine.MIME_DOCX -> "docx"
        OfficeExportEngine.MIME_ICS -> "ics"
        "image/svg+xml" -> "svg"
        "text/xml", "application/xml" -> "xml"
        "text/markdown" -> "md"
        "application/json" -> "json"
        "text/csv" -> "csv"
        "text/html" -> "html"
        "text/plain" -> "txt"
        "text/javascript", "application/javascript" -> "js"
        "text/x-python" -> "py"
        "application/pdf" -> "pdf"
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        else -> null
    }
}

private fun decodeDataUrlBytes(dataUrl: String): ByteArray? {
    if (!dataUrl.startsWith("data:")) return null
    val commaIndex = dataUrl.indexOf(',')
    if (commaIndex < 0) return null
    val header = dataUrl.substring(5, commaIndex)
    val payload = dataUrl.substring(commaIndex + 1)
    return if (header.contains(";base64", ignoreCase = true)) {
        val normalized = payload.replace(Regex("\\s+"), "")
        runCatching { Base64.decode(normalized, Base64.DEFAULT) }.getOrNull()
    } else {
        decodePercentEncodedUtf8(payload)
    }
}

internal fun decodePercentEncodedUtf8(input: String): ByteArray {
    val out = ByteArrayOutputStream(input.length)
    var i = 0
    while (i < input.length) {
        val c = input[i]
        if (c == '%' && i + 2 < input.length) {
            val hi = Character.digit(input[i + 1], 16)
            val lo = Character.digit(input[i + 2], 16)
            if (hi >= 0 && lo >= 0) {
                out.write((hi shl 4) or lo)
                i += 3
                continue
            }
        }
        val charBytes = c.toString().toByteArray(Charsets.UTF_8)
        out.write(charBytes)
        i++
    }
    return out.toByteArray()
}

private fun extractFileName(
    url: String,
    contentDisposition: String?,
    mimetype: String?
): String {
    if (!contentDisposition.isNullOrBlank()) {
        val utf8Match = Regex("filename\\*=(?:UTF-8''|utf-8'')([^;]+)")
            .find(contentDisposition)?.groupValues?.getOrNull(1)
        if (!utf8Match.isNullOrBlank()) {
            val decoded = runCatching { URLDecoder.decode(utf8Match.trim('"', ' '), "UTF-8") }
                .getOrNull()
            if (!decoded.isNullOrBlank()) return sanitizeFileName(decoded, mimetype)
        }
        val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.getOrNull(1)
        if (!plainMatch.isNullOrBlank()) {
            return sanitizeFileName(plainMatch.trim(), mimetype)
        }
    }
    val guessed = URLUtil.guessFileName(url, contentDisposition, mimetype)
    return sanitizeFileName(guessed, mimetype)
}

private fun sanitizeFileName(rawName: String, mimeType: String?): String {
    val cleanedRaw = rawName
        .trim()
        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
    val clean = if (cleanedRaw.isBlank() ||
        cleanedRaw.equals("downloadfile", ignoreCase = true) ||
        cleanedRaw.equals("downloadfile.bin", ignoreCase = true)
    ) {
        "studio_file"
    } else {
        cleanedRaw
    }
    if (clean.contains('.') && !clean.endsWith(".bin")) {
        return clean
    }
    val ext = fallbackExtensionForMime(mimeType)
    return if (!ext.isNullOrBlank()) {
        val base = clean.removeSuffix(".bin")
        "$base.$ext"
    } else {
        clean
    }
}

private fun saveBytesToMediaStoreDownloads(
    context: Context,
    fileName: String,
    mimeType: String,
    bytes: ByteArray
): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    val resolver = context.contentResolver

    fun tryInsert(targetMime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, targetMime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(bytes)
            } != null
        }.getOrDefault(false)
        if (!written) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        val done = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
        }
        resolver.update(uri, done, null, null)
        return uri
    }

    return runCatching { tryInsert(mimeType) }.getOrNull()
        ?: runCatching { tryInsert("application/octet-stream") }.getOrNull()
}

private fun downloadUrlToBytes(
    url: String,
    userAgent: String?,
    referer: String?
): Pair<ByteArray, String?>? {
    return runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15000
            readTimeout = 30000
            val cookie = CookieManager.getInstance().getCookie(url)
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        try {
            if (connection.responseCode !in 200..299) return@runCatching null
            val bytes = connection.inputStream.use { it.readBytes() }
            val mime = connection.contentType?.substringBefore(';')?.trim()
            bytes to mime
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}

private fun looksLikeDownloadRequest(uri: Uri): Boolean {
    val query = uri.query?.lowercase().orEmpty()
    if (query.contains("response-content-disposition=attachment") ||
        query.contains("download=1") ||
        query.contains("download=true")
    ) {
        return true
    }
    val path = uri.lastPathSegment?.lowercase().orEmpty()
    val downloadExts = listOf(
        ".zip", ".pdf", ".json", ".csv", ".txt", ".py", ".kt", ".js",
        ".pptx", ".xlsx", ".docx", ".ics", ".md", ".svg",
        ".png", ".jpg", ".jpeg", ".webp", ".mp3", ".wav", ".mp4", ".bin"
    )
    return downloadExts.any { path.endsWith(it) }
}

private fun isInternalWorkspaceHost(host: String): Boolean {
    if (host.isBlank()) return false
    val allowedSuffixes = listOf(
        "arena.ai",
        "lmarena.ai",
        "aistudio.google.com",
        "makersuite.google.com",
        "ai.google.dev",
        "accounts.google.com",
        "accounts.youtube.com",
        "myaccount.google.com",
        "gds.google.com",
        "console.cloud.google.com",
        "googleusercontent.com",
        "usercontent.goog",
        "gstatic.com",
        "storage.googleapis.com",
        "firebasestorage.googleapis.com",
        "google.com",
        "github.com",
        "discord.com",
        "challenges.cloudflare.com"
    )
    return allowedSuffixes.any { suffix ->
        host == suffix || host.endsWith(".$suffix")
    }
}

private fun openInExternalBrowser(context: Context, uri: Uri) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }
}

private fun enqueueSystemDownload(
    context: Context,
    url: String,
    fileName: String,
    userAgent: String?,
    referer: String?,
    mimetype: String?
): Boolean {
    return runCatching {
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            if (!mimetype.isNullOrBlank()) {
                setMimeType(mimetype)
            }
            val cookie = CookieManager.getInstance().getCookie(url)
            if (!cookie.isNullOrBlank()) {
                addRequestHeader("Cookie", cookie)
            }
            if (!userAgent.isNullOrBlank()) {
                addRequestHeader("User-Agent", userAgent)
            }
            if (!referer.isNullOrBlank()) {
                addRequestHeader("Referer", referer)
            }
            setTitle(fileName)
            setDescription("AI Studio")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        true
    }.getOrDefault(false)
}

private fun fetchWikipediaThumbnailDataUrl(query: String): String {
    val cleanQuery = query.trim()
    if (cleanQuery.isBlank()) return ""

    val langHosts = listOf("en.wikipedia.org", "ru.wikipedia.org")
    for (wikiHost in langHosts) {
        val thumbUrl = queryWikipediaThumbnailUrl(wikiHost, cleanQuery)
        if (!thumbUrl.isNullOrBlank()) {
            val dataUrl = downloadImageAsDataUrl(thumbUrl)
            if (dataUrl.isNotBlank()) return dataUrl
        }
    }
    return ""
}

private fun queryWikipediaThumbnailUrl(wikiHost: String, query: String): String? {
    return runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val apiUrl = "https://$wikiHost/w/api.php?action=query&generator=search&gsrsearch=$encoded" +
            "&gsrlimit=3&prop=pageimages&piprop=thumbnail&pithumbsize=1000&format=json"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 9000
            readTimeout = 9000
            setRequestProperty("User-Agent", "AIStudioAgent/1.0 (Android WebView)")
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val pages = json.optJSONObject("query")?.optJSONObject("pages") ?: return@runCatching null
            val sortedPages = mutableListOf<Pair<Int, JSONObject>>()
            val keys = pages.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val pageObj = pages.optJSONObject(key) ?: continue
                sortedPages += pageObj.optInt("index", Int.MAX_VALUE) to pageObj
            }
            sortedPages.sortBy { it.first }
            for ((_, pageObj) in sortedPages) {
                val src = pageObj.optJSONObject("thumbnail")?.optString("source")?.trim()
                if (!src.isNullOrBlank()) return@runCatching src
            }
            null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

private fun downloadImageAsDataUrl(imageUrl: String): String {
    return runCatching {
        val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("User-Agent", "AIStudioAgent/1.0 (Android WebView)")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching ""
            val maxBytes = 2_500_000
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return@runCatching ""
                    out.write(buf, 0, n)
                }
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) return@runCatching ""
            val rawMime = conn.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val isPng = rawMime == "image/png" || (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
            val isJpeg = rawMime == "image/jpeg" || rawMime == "image/jpg" || (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte())

            val (finalMime, finalBytes) = when {
                isPng && BitmapFactory.decodeByteArray(bytes, 0, bytes.size) != null -> "image/png" to bytes
                isJpeg && BitmapFactory.decodeByteArray(bytes, 0, bytes.size) != null -> "image/jpeg" to bytes
                else -> {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching ""
                    try {
                        val converted = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 90, converted)
                        "image/jpeg" to converted.toByteArray()
                    } finally {
                        bmp.recycle()
                    }
                }
            }
            val b64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP)
            "data:$finalMime;base64,$b64"
        } finally {
            conn.disconnect()
        }
    }.getOrDefault("")
}
