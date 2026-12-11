package com.example.ui.webview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cookie
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.model.TaskAgentState

private class AccountWebViewUiHolder(
    val webView: WebView,
    var desktopMode: Boolean = false,
    var pageProgress: Int = 100,
    var canGoBack: Boolean = false,
    var canGoForward: Boolean = false
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TaskBrowserOverlayHost(
    isVisible: Boolean,
    taskState: TaskAgentState,
    controller: TaskBrowserController,
    onUrlOrTitleChanged: (url: String, title: String) -> Unit,
    onPauseAgent: () -> Unit,
    onResumeAgent: () -> Unit,
    onConfirmPendingAction: () -> Unit = {},
    onCancelPendingAction: () -> Unit = {},
    onStopAgent: () -> Unit,
    onCloseOverlay: () -> Unit,
    onShowMessage: (String) -> Unit,
    keepAliveInBackground: Boolean = true,
    activeAccountKey: String = "",
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val routeState by controller.routeState.collectAsStateWithLifecycle()
    val latestKeepAlive by rememberUpdatedState(keepAliveInBackground)
    val normalizedAccountKey = remember(activeAccountKey) {
        TaskBrowserController.normalizeAccountKey(activeAccountKey)
    }
    val latestAccountKey by rememberUpdatedState(normalizedAccountKey)
    val latestTaskUrl by rememberUpdatedState(taskState.currentUrl)
    var webViewSessionKey by remember { mutableIntStateOf(0) }
    val sessionHolders = remember { mutableMapOf<String, AccountWebViewUiHolder>() }
    var attachedAccountKey by remember { mutableStateOf<String?>(null) }
    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var desktopMode by remember { mutableStateOf(false) }
    var pageProgress by remember { mutableIntStateOf(100) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var urlDraft by remember(normalizedAccountKey, taskState.currentUrl) {
        mutableStateOf(
            if (taskState.currentUrl == "about:blank") "https://www.google.com" else taskState.currentUrl
        )
    }
    var showCookiesDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = isVisible) {
        if (canGoBack) {
            controller.goBack()
        } else {
            controller.triggerLivePreviewCapture(force = true)
            onCloseOverlay()
        }
    }

    DisposableEffect(lifecycleOwner, webViewInstance) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> webViewInstance?.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    if (!latestKeepAlive) {
                        webViewInstance?.onPause()
                    }
                    controller.flushCookies()
                }
                Lifecycle.Event.ON_STOP -> controller.flushCookies()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            controller.flushCookies()
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(controller) {
        onDispose {
            sessionHolders.forEach { (acctKey, holder) ->
                controller.captureWebViewState(acctKey, holder.webView)
                runCatching {
                    (holder.webView.parent as? ViewGroup)?.removeView(holder.webView)
                    holder.webView.destroy()
                }
            }
            sessionHolders.clear()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .zIndex(if (isVisible) 10f else -2f)
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top interactive browser bar (URL, nav, cookies, close)
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 2.dp
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        IconButton(
                            onClick = { controller.goBack() },
                            enabled = canGoBack,
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.cd_back),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        IconButton(
                            onClick = { controller.goForward() },
                            enabled = canGoForward,
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                contentDescription = stringResource(R.string.cd_forward),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = 10.dp, end = 4.dp)
                            ) {
                                BasicTextField(
                                    value = urlDraft,
                                    onValueChange = { urlDraft = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                    keyboardActions = KeyboardActions(
                                        onGo = { controller.loadUrl(urlDraft) }
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .onPreviewKeyEvent { evt ->
                                            if (evt.type == KeyEventType.KeyDown &&
                                                (evt.key == Key.Enter || evt.key == Key.NumPadEnter)
                                            ) {
                                                controller.loadUrl(urlDraft)
                                                true
                                            } else {
                                                false
                                            }
                                        }
                                        .testTag("task_browser_url_input")
                                )
                                IconButton(
                                    onClick = { controller.loadUrl(urlDraft) },
                                    modifier = Modifier
                                        .size(30.dp)
                                        .testTag("task_browser_go_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                        contentDescription = stringResource(R.string.cd_forward),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                        IconButton(
                            onClick = { controller.reload() },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.cd_reload),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        IconButton(
                            onClick = {
                                val next = !desktopMode
                                desktopMode = next
                                sessionHolders[normalizedAccountKey]?.desktopMode = next
                                controller.applyDesktopMode(next, reload = true)
                            },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = if (desktopMode) {
                                    Icons.Rounded.DesktopWindows
                                } else {
                                    Icons.Rounded.PhoneAndroid
                                },
                                contentDescription = stringResource(R.string.cd_desktop_mode),
                                tint = if (desktopMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Surface(
                            onClick = { controller.toggleRouteModeAndReload(urlDraft) },
                            shape = RoundedCornerShape(999.dp),
                            color = if (routeState.mode == TaskRouteMode.DIRECT) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("task_browser_route_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = if (routeState.mode == TaskRouteMode.DIRECT) {
                                        Icons.Rounded.Public
                                    } else {
                                        Icons.Rounded.VpnLock
                                    },
                                    contentDescription = stringResource(R.string.task_route_toggle_cd),
                                    tint = if (routeState.mode == TaskRouteMode.DIRECT) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    },
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = routeState.mode.shortLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (routeState.mode == TaskRouteMode.DIRECT) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    }
                                )
                            }
                        }
                        Surface(
                            onClick = { showCookiesDialog = true },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.testTag("task_browser_cookies_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Cookie,
                                    contentDescription = stringResource(R.string.task_cookies_title),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = stringResource(R.string.task_cookies_short),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                controller.triggerLivePreviewCapture(force = true)
                                onCloseOverlay()
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("task_browser_close_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_close),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    val statusBanner = routeState.statusLabel
                    if (!statusBanner.isNullOrBlank()) {
                        Text(
                            text = statusBanner,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (routeState.mode == TaskRouteMode.DIRECT) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 3.dp)
                                .testTag("task_browser_route_status")
                        )
                    }
                    if (pageProgress in 1..99) {
                        LinearProgressIndicator(
                            progress = { pageProgress / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // Live Task WebView (per-account isolated WebView instances inside a stable container)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                fun getOrCreateHolder(ctx: Context, accountKey: String): Pair<AccountWebViewUiHolder, Boolean> {
                    sessionHolders[accountKey]?.let { existing ->
                        return existing to false
                    }
                    val persisted = controller.exportPersistedSession(
                        accountKey = accountKey,
                        fallbackUrl = latestTaskUrl
                    )
                    var holderRef: AccountWebViewUiHolder? = null
                    val wv = WebView(ctx).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        val createdWv = this
                        CookieManager.getInstance().apply {
                            setAcceptCookie(true)
                            setAcceptThirdPartyCookies(createdWv, true)
                        }
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            allowContentAccess = true
                            allowFileAccess = false
                            useWideViewPort = true
                            loadWithOverviewMode = persisted.desktopMode
                            builtInZoomControls = true
                            displayZoomControls = false
                            setSupportZoom(true)
                            javaScriptCanOpenWindowsAutomatically = true
                            setSupportMultipleWindows(false)
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            cacheMode = WebSettings.LOAD_DEFAULT
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                holderRef?.pageProgress = newProgress
                                if (accountKey == latestAccountKey) {
                                    pageProgress = newProgress
                                }
                            }

                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                val safeUrl = view?.url.orEmpty()
                                if (!controller.isErrorUrl(safeUrl) && accountKey == latestAccountKey) {
                                    onUrlOrTitleChanged(safeUrl, title.orEmpty())
                                }
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                val canB = view?.canGoBack() == true
                                val canF = view?.canGoForward() == true
                                holderRef?.canGoBack = canB
                                holderRef?.canGoForward = canF
                                if (!url.isNullOrBlank() && !controller.isErrorUrl(url)) {
                                    controller.onPageStartedForAccount(accountKey, url)
                                    if (accountKey == latestAccountKey) {
                                        urlDraft = url
                                        onUrlOrTitleChanged(url, view?.title.orEmpty())
                                    }
                                } else if (url.isNullOrBlank() && accountKey == latestAccountKey) {
                                    controller.setPageLoading(true)
                                }
                                if (accountKey == latestAccountKey) {
                                    canGoBack = canB
                                    canGoForward = canF
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                controller.onPageFinishedForAccount(accountKey, url, view?.title)
                                controller.flushCookies()
                                val canB = view?.canGoBack() == true
                                val canF = view?.canGoForward() == true
                                holderRef?.canGoBack = canB
                                holderRef?.canGoForward = canF
                                if (accountKey == latestAccountKey) {
                                    canGoBack = canB
                                    canGoForward = canF
                                    if (!url.isNullOrBlank() && !controller.isErrorUrl(url)) {
                                        urlDraft = url
                                        onUrlOrTitleChanged(url, view?.title.orEmpty())
                                    }
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request?.isForMainFrame == true && accountKey == latestAccountKey) {
                                    controller.onMainFrameNetworkError(
                                        url = request.url?.toString(),
                                        errorCode = error?.errorCode ?: ERROR_UNKNOWN,
                                        description = error?.description?.toString()
                                    )
                                }
                            }

                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?
                            ) {
                                handler?.cancel()
                                if (accountKey == latestAccountKey) {
                                    controller.onMainFrameSslError(
                                        url = error?.url,
                                        primaryError = error?.primaryError ?: -1
                                    )
                                }
                            }

                            override fun doUpdateVisitedHistory(
                                view: WebView?,
                                url: String?,
                                isReload: Boolean
                            ) {
                                val canB = view?.canGoBack() == true
                                val canF = view?.canGoForward() == true
                                holderRef?.canGoBack = canB
                                holderRef?.canGoForward = canF
                                if (accountKey == latestAccountKey) {
                                    canGoBack = canB
                                    canGoForward = canF
                                    if (!url.isNullOrBlank() && !controller.isErrorUrl(url)) {
                                        urlDraft = url
                                        onUrlOrTitleChanged(url, view?.title.orEmpty())
                                    }
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                (view?.parent as? ViewGroup)?.removeView(view)
                                view?.destroy()
                                sessionHolders.remove(accountKey)
                                if (accountKey == latestAccountKey) {
                                    attachedAccountKey = null
                                    webViewInstance = null
                                    webViewSessionKey += 1
                                }
                                return true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val scheme = request?.url?.scheme?.lowercase() ?: return false
                                return scheme != "http" &&
                                    scheme != "https" &&
                                    scheme != "about" &&
                                    scheme != "data" &&
                                    scheme != "blob"
                            }
                        }
                    }
                    val holder = AccountWebViewUiHolder(
                        webView = wv,
                        desktopMode = persisted.desktopMode
                    )
                    holderRef = holder
                    sessionHolders[accountKey] = holder
                    return holder to true
                }

                AndroidView(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("task_browser_webview"),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                    },
                    update = { container ->
                        // Force Compose dependency tracking on crash recovery key
                        @Suppress("UNUSED_EXPRESSION")
                        webViewSessionKey

                        val currentHolder = sessionHolders[normalizedAccountKey]
                        val needsAttach = attachedAccountKey != normalizedAccountKey ||
                            container.childCount == 0 ||
                            currentHolder == null ||
                            container.getChildAt(0) !== currentHolder.webView

                        if (needsAttach) {
                            val prevKey = attachedAccountKey
                            if (prevKey != null && prevKey != normalizedAccountKey) {
                                sessionHolders[prevKey]?.let { prevHolder ->
                                    controller.captureWebViewState(prevKey, prevHolder.webView)
                                }
                            }
                            container.removeAllViews()
                            val (holder, createdFresh) = getOrCreateHolder(container.context, normalizedAccountKey)
                            (holder.webView.parent as? ViewGroup)?.removeView(holder.webView)
                            container.addView(
                                holder.webView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                            controller.attach(
                                webView = holder.webView,
                                desktopMode = holder.desktopMode,
                                accountKey = normalizedAccountKey
                            )
                            val isSessionActive = isVisible || taskState.hasActiveBrowserSession
                            if (createdFresh) {
                                val restored = controller.restoreWebViewStateIfPresent(
                                    normalizedAccountKey,
                                    holder.webView
                                )
                                if (!restored) {
                                    val savedHttpUrl = controller.exportPersistedSession(
                                        accountKey = normalizedAccountKey,
                                        fallbackUrl = latestTaskUrl
                                    ).currentUrl
                                        .takeIf { it.startsWith("http") && !controller.isErrorUrl(it) }
                                    if (savedHttpUrl != null) {
                                        controller.loadUrl(savedHttpUrl)
                                    } else if (isSessionActive) {
                                        controller.loadUrl("https://www.google.com")
                                    }
                                }
                            } else if (isSessionActive) {
                                val currentWvUrl = holder.webView.url.orEmpty()
                                val savedHttpUrl = controller.exportPersistedSession(
                                    accountKey = normalizedAccountKey,
                                    fallbackUrl = latestTaskUrl
                                ).currentUrl
                                    .takeIf { it.startsWith("http") && !controller.isErrorUrl(it) }
                                if ((currentWvUrl.isBlank() || currentWvUrl == "about:blank") && !controller.isErrorUrl(currentWvUrl)) {
                                    controller.loadUrl(savedHttpUrl ?: "https://www.google.com")
                                }
                            }
                            attachedAccountKey = normalizedAccountKey
                            webViewInstance = holder.webView
                            desktopMode = holder.desktopMode
                            pageProgress = holder.pageProgress
                            canGoBack = holder.webView.canGoBack()
                            canGoForward = holder.webView.canGoForward()
                            val liveUrl = holder.webView.url?.takeIf {
                                !controller.isErrorUrl(it) && it != "about:blank"
                            }
                            if (!liveUrl.isNullOrBlank()) {
                                urlDraft = liveUrl
                            } else if (!latestTaskUrl.startsWith("http")) {
                                urlDraft = "https://www.google.com"
                            }
                        } else if (isVisible || taskState.hasActiveBrowserSession) {
                            val currentWvUrl = currentHolder.webView.url.orEmpty()
                            if (currentWvUrl.isBlank() || currentWvUrl == "about:blank") {
                                val savedHttpUrl = controller.exportPersistedSession(
                                    accountKey = normalizedAccountKey,
                                    fallbackUrl = latestTaskUrl
                                ).currentUrl
                                    .takeIf { it.startsWith("http") && !controller.isErrorUrl(it) }
                                controller.loadUrl(savedHttpUrl ?: "https://www.google.com")
                            }
                        }
                    }
                )
            }

            // Bottom Task Control Bar inside the separate browser
            if (taskState.isRunning || taskState.needsUserAttention) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    val pending = taskState.pendingConfirmation
                    if (taskState.isAwaitingConfirmation && pending != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = pending.title,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.error
                            )
                            Text(
                                text = pending.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = onConfirmPendingAction,
                                    modifier = Modifier
                                        .weight(1f)
                                        .minimumInteractiveComponentSize()
                                        .testTag("task_browser_confirm_button")
                                ) {
                                    Text(stringResource(R.string.task_confirm_execute), maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = onCancelPendingAction,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("task_browser_cancel_confirm_button")
                                ) {
                                    Text(stringResource(R.string.task_confirm_cancel), maxLines = 1)
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = when {
                                        taskState.isPaused -> taskState.pauseReason
                                            ?: stringResource(R.string.task_paused_human_default)
                                        taskState.rateLimitCooldownSeconds != null ->
                                            "Лимит запросов: повтор через ${taskState.rateLimitCooldownSeconds} с"
                                        else -> "Шаг ${taskState.stepCount}: ${taskState.currentSubgoal}"
                                    },
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                    color = if (taskState.isPaused) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (taskState.isPaused) {
                                    Button(
                                        onClick = onResumeAgent,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("task_browser_resume_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.PlayArrow,
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(stringResource(R.string.task_action_resume))
                                    }
                                } else if (taskState.isRunning) {
                                    OutlinedButton(
                                        onClick = onPauseAgent,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("task_browser_pause_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Pause,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(stringResource(R.string.task_action_take_over))
                                    }
                                }
                                IconButton(
                                    onClick = onStopAgent,
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Stop,
                                        contentDescription = stringResource(R.string.cd_stop),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCookiesDialog) {
        TaskCookiesDialog(
            currentUrl = taskState.currentUrl.ifBlank { urlDraft },
            controller = controller,
            onDismiss = { showCookiesDialog = false },
            onShowMessage = onShowMessage
        )
    }
}

@Composable
private fun TaskCookiesDialog(
    currentUrl: String,
    controller: TaskBrowserController,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    var existingCookies by remember(currentUrl) {
        mutableStateOf(controller.getCookiesForUrl(currentUrl))
    }
    var customCookiesInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.task_cookies_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.task_cookies_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = currentUrl,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val count = existingCookies.split(';').count { it.contains('=') }
                        Text(
                            text = if (count > 0) {
                                stringResource(R.string.task_cookies_active_count, count)
                            } else {
                                stringResource(R.string.task_cookies_none)
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                HorizontalDivider()

                OutlinedTextField(
                    value = customCookiesInput,
                    onValueChange = { customCookiesInput = it },
                    label = { Text(stringResource(R.string.task_cookies_paste_label)) },
                    placeholder = { Text("session_id=abc123; cf_clearance=...") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            controller.flushCookies()
                            onShowMessage(currentUrl.let { "Cookies сохранены на диск" })
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.task_cookies_save_flush), maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            val cleared = controller.clearCookiesForUrl(currentUrl)
                            existingCookies = controller.getCookiesForUrl(currentUrl)
                            onShowMessage("Очищено cookie: $cleared")
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.task_cookies_clear_site), maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val count = controller.applyCookiesToUrl(currentUrl, customCookiesInput)
                    if (count > 0) {
                        existingCookies = controller.getCookiesForUrl(currentUrl)
                        onShowMessage("Применено cookies: $count")
                        onDismiss()
                    } else {
                        controller.flushCookies()
                        onDismiss()
                    }
                }
            ) {
                Text(
                    if (customCookiesInput.isNotBlank()) stringResource(R.string.task_cookies_apply)
                    else stringResource(R.string.action_close)
                )
            }
        },
        dismissButton = {
            if (customCookiesInput.isNotBlank()) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
    )
}
