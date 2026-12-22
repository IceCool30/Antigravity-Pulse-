package com.example.data.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import com.example.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class BrowserQuickLink(
    val id: String,
    val label: String,
    val subtitle: String,
    val url: String
)

data class PulseBrowserTabState(
    val id: String,
    val title: String = "New Tab",
    val url: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isDesktopMode: Boolean = false,
    val loadProgress: Int = 100,
    val rendererGeneration: Int = 0,
    val continuityState: WebViewContinuityState = WebViewContinuityState()
)

val ConnectedAppBrowserLinks: List<BrowserQuickLink> = listOf(
    BrowserQuickLink("t3_code", "T3 Code", "app.t3.codes", "https://app.t3.codes/"),
    BrowserQuickLink("ai_studio", "AI Studio", "aistudio.google.com", "https://aistudio.google.com/prompts/new_chat"),
    BrowserQuickLink("gemini", "Gemini", "gemini.google.com", "https://gemini.google.com/app"),
    BrowserQuickLink("github", "GitHub", "github.com", "https://github.com/"),
    BrowserQuickLink("vercel", "Vercel", "vercel.com", "https://vercel.com/dashboard"),
    BrowserQuickLink("supabase", "Supabase", "supabase.com", "https://supabase.com/dashboard/projects"),
    BrowserQuickLink("google", "Google", "google.com", "https://www.google.com/")
)

/**
 * Multi-tab RAM-pinned browser manager that shares the app's unified cookie jar and OAuth sessions
 * across Google AI Studio, Gemini, GitHub, Vercel, Supabase, and any custom URL or preview host.
 */
object PulseBrowserManager {
    const val MAX_LIVE_WEBVIEWS = 6

    private val tabCounter = AtomicInteger(1)

    @SuppressLint("StaticFieldLeak")
    private val tabWebViews = ConcurrentHashMap<String, WebView>()
    private val tabDefaultUserAgents = ConcurrentHashMap<String, String>()
    private val tabLastGoodUrls = ConcurrentHashMap<String, String>()
    private val tabMainFrameFailed = ConcurrentHashMap<String, Boolean>()
    private val tabStateBackups = ConcurrentHashMap<String, WebViewStateBackup>()
    private val tabPendingRestoreScroll = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val tabLastAccessedAt = ConcurrentHashMap<String, Long>()
    private var pinnedSinceElapsedMs: Long = 0L
    private var domLagBoosterActive: Boolean = true

    @Volatile
    private var pageEventCallback: ((String) -> Unit)? = null

    private val initialTab = PulseBrowserTabState(id = "tab_1")

    private val _tabs = MutableStateFlow(listOf(initialTab))
    val tabs: StateFlow<List<PulseBrowserTabState>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow(initialTab.id)
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    private val _activeTabCanGoBack = MutableStateFlow(initialTab.canGoBack)
    val activeTabCanGoBack: StateFlow<Boolean> = _activeTabCanGoBack.asStateFlow()

    private val _isAddressBarVisible = MutableStateFlow(true)
    val isAddressBarVisible: StateFlow<Boolean> = _isAddressBarVisible.asStateFlow()

    private fun syncActiveTabCanGoBack() {
        val activeId = _activeTabId.value
        val canGoBack = _tabs.value.firstOrNull { it.id == activeId }?.canGoBack == true
        if (_activeTabCanGoBack.value != canGoBack) {
            _activeTabCanGoBack.value = canGoBack
        }
    }

    fun activeTab(): PulseBrowserTabState {
        val current = _tabs.value
        return current.firstOrNull { it.id == _activeTabId.value } ?: current.first()
    }

    fun setAddressBarVisible(visible: Boolean) {
        _isAddressBarVisible.value = visible
    }

    fun toggleAddressBar() {
        _isAddressBarVisible.value = !_isAddressBarVisible.value
    }

    fun openNewTab(initialUrl: String = ""): PulseBrowserTabState {
        val id = "tab_${tabCounter.incrementAndGet()}"
        val resolved = if (initialUrl.isBlank()) "" else resolveAddressInput(initialUrl).orEmpty()
        val newTab = PulseBrowserTabState(
            id = id,
            title = if (resolved.isBlank()) "New Tab" else hostLabelFromUrl(resolved),
            url = resolved
        )
        _tabs.value = _tabs.value + newTab
        _activeTabId.value = id
        tabLastAccessedAt[id] = SystemClock.elapsedRealtime()
        syncActiveTabCanGoBack()
        if (resolved.isNotBlank()) {
            tabLastGoodUrls[id] = resolved
        }
        return newTab
    }

    fun selectTab(tabId: String) {
        if (_tabs.value.any { it.id == tabId }) {
            _activeTabId.value = tabId
            tabLastAccessedAt[tabId] = SystemClock.elapsedRealtime()
            syncActiveTabCanGoBack()
        }
    }

    fun closeTab(tabId: String) {
        val existing = _tabs.value
        val closingIndex = existing.indexOfFirst { it.id == tabId }
        if (closingIndex < 0) return

        destroyTabWebView(tabId)
        val remaining = existing.filterNot { it.id == tabId }
        if (remaining.isEmpty()) {
            val fresh = PulseBrowserTabState(id = "tab_${tabCounter.incrementAndGet()}")
            _tabs.value = listOf(fresh)
            _activeTabId.value = fresh.id
        } else {
            _tabs.value = remaining
            if (_activeTabId.value == tabId) {
                val nextIdx = (closingIndex - 1).coerceIn(0, remaining.lastIndex)
                _activeTabId.value = remaining[nextIdx].id
            }
        }
        syncActiveTabCanGoBack()
    }

    private fun destroyTabWebView(tabId: String) {
        val wv = tabWebViews.remove(tabId)
        tabDefaultUserAgents.remove(tabId)
        tabLastGoodUrls.remove(tabId)
        tabMainFrameFailed.remove(tabId)
        tabStateBackups.remove(tabId)
        tabPendingRestoreScroll.remove(tabId)
        tabLastAccessedAt.remove(tabId)
        if (tabWebViews.isEmpty()) {
            pinnedSinceElapsedMs = 0L
        }
        if (wv != null) {
            WebViewOfflineCacheHelper.runOnMainThread {
                try {
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.stopLoading()
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
        }
        WorkspaceMemoryKeepAliveCoordinator.notifyWorkspaceTopologyChanged()
    }

    /**
     * Hibernates a single inactive tab by saving its [WebViewStateBackup] and releasing its
     * live [WebView] while keeping the tab entry in `_tabs` so switching back restores it seamlessly.
     */
    private fun hibernateTabWebView(tabId: String) {
        val wv = tabWebViews.remove(tabId) ?: return
        tabDefaultUserAgents.remove(tabId)
        if (tabWebViews.isEmpty()) {
            pinnedSinceElapsedMs = 0L
        }
        WebViewOfflineCacheHelper.runOnMainThread {
            try {
                WebViewOfflineCacheHelper.captureStateBackup(wv)?.let { tabStateBackups[tabId] = it }
                wv.stopLoading()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {
            }
        }
        updateTab(tabId) { it.copy(rendererGeneration = it.rendererGeneration + 1) }
        WorkspaceMemoryKeepAliveCoordinator.notifyWorkspaceTopologyChanged()
    }

    /**
     * Caps live RAM-pinned browser WebViews to [maxLive] by hibernating the least-recently-used
     * inactive tabs (never evicting the active tab).
     */
    fun hibernateOldestInactiveTabs(maxLive: Int = MAX_LIVE_WEBVIEWS) {
        val targetCap = maxLive.coerceAtLeast(1)
        if (tabWebViews.size <= targetCap) return
        val activeId = _activeTabId.value
        val candidates = tabWebViews.keys
            .filter { it != activeId }
            .sortedBy { tabLastAccessedAt[it] ?: 0L }
        val evictCount = (tabWebViews.size - targetCap).coerceAtLeast(0)
        candidates.take(evictCount).forEach { id ->
            hibernateTabWebView(id)
        }
    }

    fun clearAllCachedSnapshots() {
        val current = _tabs.value
        if (current.any { it.continuityState.cachedSnapshot != null }) {
            _tabs.value = current.map { tab ->
                if (tab.continuityState.cachedSnapshot != null) {
                    tab.copy(continuityState = tab.continuityState.copy(cachedSnapshot = null))
                } else {
                    tab
                }
            }
        }
    }

    fun isAnyTabVisibleInForeground(): Boolean =
        tabWebViews.values.any { it.visibility == View.VISIBLE }

    fun lastAccessedElapsedMs(): Long =
        tabLastAccessedAt.values.maxOrNull() ?: 0L

    private fun updateTab(tabId: String, transform: (PulseBrowserTabState) -> PulseBrowserTabState) {
        _tabs.value = _tabs.value.map { tab ->
            if (tab.id == tabId) transform(tab) else tab
        }
        syncActiveTabCanGoBack()
    }

    fun navigateActiveTab(rawInput: String): String? {
        val resolved = resolveAddressInput(rawInput) ?: return null
        val targetId = activeTab().id
        tabLastGoodUrls[targetId] = resolved
        tabMainFrameFailed[targetId] = false
        tabLastAccessedAt[targetId] = SystemClock.elapsedRealtime()
        updateTab(targetId) {
            it.copy(
                url = resolved,
                title = hostLabelFromUrl(resolved),
                loadProgress = 12
            )
        }
        tabWebViews[targetId]?.let { wv ->
            WebViewOfflineCacheHelper.runOnMainThread {
                if (tabWebViews[targetId] === wv) {
                    wv.loadUrl(resolved)
                }
            }
        }
        return resolved
    }

    fun goBackActiveTab(): Boolean {
        val tab = activeTab()
        val wv = tabWebViews[tab.id] ?: return false
        return if (wv.canGoBack()) {
            wv.goBack()
            refreshTabHistoryState(tab.id, wv)
            true
        } else {
            false
        }
    }

    fun goForwardActiveTab(): Boolean {
        val tab = activeTab()
        val wv = tabWebViews[tab.id] ?: return false
        return if (wv.canGoForward()) {
            wv.goForward()
            refreshTabHistoryState(tab.id, wv)
            true
        } else {
            false
        }
    }

    fun reloadActiveTab() {
        val tab = activeTab()
        val wv = tabWebViews[tab.id] ?: return
        WebViewOfflineCacheHelper.runOnMainThread {
            if (tabWebViews[tab.id] !== wv) return@runOnMainThread
            val live = wv.url
            if (!live.isNullOrBlank() && RetainedWebViewManager.isSafeHttpUrl(live)) {
                wv.reload()
            } else if (tab.url.isNotBlank() && RetainedWebViewManager.isSafeHttpUrl(tab.url)) {
                wv.loadUrl(tab.url)
            }
        }
    }

    fun reloadOrRetryActiveTab() {
        val tab = activeTab()
        val wv = tabWebViews[tab.id] ?: return
        val targetUrl = tabLastGoodUrls[tab.id]?.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
            ?: tab.url.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
            ?: return
        WebViewOfflineCacheHelper.runOnMainThread {
            if (tabWebViews[tab.id] !== wv) return@runOnMainThread
            WebViewOfflineCacheHelper.applyCacheMode(wv, isOnline = true)
            val prev = tab.continuityState
            val snap = if (!prev.hadMainFrameError) {
                WebViewOfflineCacheHelper.captureWebViewSnapshot(wv) ?: prev.cachedSnapshot
            } else {
                prev.cachedSnapshot
            }
            updateTab(tab.id) {
                it.copy(
                    continuityState = prev.copy(
                        status = OfflineRecoveryStatus.RECONNECTING,
                        cachedSnapshot = snap,
                        showingSnapshotShield = prev.hadMainFrameError || snap != null,
                        statusMessage = "Refreshing page..."
                    )
                )
            }
            tabMainFrameFailed[tab.id] = false
            wv.loadUrl(targetUrl)
        }
    }

    fun dismissActiveRestoredBanner() {
        val tab = activeTab()
        if (tab.continuityState.status == OfflineRecoveryStatus.RESTORED) {
            updateTab(tab.id) {
                it.copy(
                    continuityState = it.continuityState.copy(
                        status = OfflineRecoveryStatus.ONLINE,
                        statusMessage = ""
                    )
                )
            }
        }
    }

    fun setActiveTabDesktopMode(enabled: Boolean) {
        val tab = activeTab()
        if (tab.isDesktopMode == enabled) return
        updateTab(tab.id) { it.copy(isDesktopMode = enabled) }
        val wv = tabWebViews[tab.id] ?: return
        WebViewOfflineCacheHelper.runOnMainThread {
            if (tabWebViews[tab.id] !== wv) return@runOnMainThread
            applyViewportAndUserAgent(tab.id, wv, desktopMode = enabled)
            val reloadUrl = wv.url?.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) } ?: tab.url
            if (RetainedWebViewManager.isSafeHttpUrl(reloadUrl)) {
                wv.loadUrl(reloadUrl)
            }
        }
    }

    private fun applyViewportAndUserAgent(tabId: String, webView: WebView, desktopMode: Boolean) {
        val baseUa = tabDefaultUserAgents[tabId].orEmpty()
            .ifBlank { webView.settings.userAgentString.orEmpty() }
        webView.settings.apply {
            userAgentString = if (desktopMode) {
                PinnedWebWorkspaceSession.buildCleanDesktopUserAgent(baseUa)
            } else {
                RetainedWebViewManager.buildCleanMobileUserAgent(baseUa)
            }
            useWideViewPort = true
            loadWithOverviewMode = desktopMode
            setSupportZoom(desktopMode)
            builtInZoomControls = desktopMode
            displayZoomControls = false
        }
    }

    private fun refreshTabHistoryState(tabId: String, webView: WebView?) {
        val back = try {
            webView?.canGoBack() == true
        } catch (_: Exception) {
            false
        }
        val forward = try {
            webView?.canGoForward() == true
        } catch (_: Exception) {
            false
        }
        updateTab(tabId) { it.copy(canGoBack = back, canGoForward = forward) }
    }

    private fun captureSnapshotIfHealthy(tabId: String, view: WebView?) {
        val target = view ?: return
        if (tabMainFrameFailed[tabId] == true) return
        WebViewOfflineCacheHelper.runOnMainThread(delayMs = 1200L) {
            if (tabWebViews[tabId] !== target || tabMainFrameFailed[tabId] == true) return@runOnMainThread
            val captured = WebViewOfflineCacheHelper.captureVisibleSnapshotThrottled(target)
            if (captured != null) {
                updateTab(tabId) {
                    it.copy(continuityState = it.continuityState.copy(cachedSnapshot = captured))
                }
            }
        }
    }

    fun onNetworkLostAll() {
        _tabs.value.forEach { tab ->
            val wv = tabWebViews[tab.id]
            WebViewOfflineCacheHelper.applyCacheMode(wv, isOnline = false)
            if (wv == null) {
                updateTab(tab.id) {
                    it.copy(continuityState = it.continuityState.copy(isOnline = false))
                }
            } else {
                WebViewOfflineCacheHelper.runOnMainThread {
                    if (tabWebViews[tab.id] !== wv) return@runOnMainThread
                    val fresh = WebViewOfflineCacheHelper.captureWebViewSnapshot(wv)
                    updateTab(tab.id) { current ->
                        val prev = current.continuityState
                        current.copy(
                            continuityState = prev.copy(
                                isOnline = false,
                                status = OfflineRecoveryStatus.OFFLINE_CACHED,
                                cachedSnapshot = fresh ?: prev.cachedSnapshot,
                                statusMessage = "Offline • Holding browser tab until internet returns"
                            )
                        )
                    }
                }
            }
        }
    }

    fun onNetworkRestoredAll(autoReloadAfterLongOutage: Boolean) {
        _tabs.value.forEach { tab ->
            val wv = tabWebViews[tab.id]
            WebViewOfflineCacheHelper.applyCacheMode(wv, isOnline = true)
            if (wv == null) {
                updateTab(tab.id) {
                    it.copy(
                        continuityState = it.continuityState.copy(
                            isOnline = true,
                            status = OfflineRecoveryStatus.ONLINE,
                            showingSnapshotShield = false,
                            statusMessage = ""
                        )
                    )
                }
            } else {
                val prev = tab.continuityState
                val needsReload = prev.hadMainFrameError || autoReloadAfterLongOutage
                if (needsReload) {
                    val targetUrl = tabLastGoodUrls[tab.id]?.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
                        ?: tab.url.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
                    if (targetUrl != null) {
                        WebViewOfflineCacheHelper.runOnMainThread {
                            if (tabWebViews[tab.id] !== wv) return@runOnMainThread
                            val snap = if (!prev.hadMainFrameError) {
                                WebViewOfflineCacheHelper.captureWebViewSnapshot(wv) ?: prev.cachedSnapshot
                            } else {
                                prev.cachedSnapshot
                            }
                            updateTab(tab.id) { current ->
                                current.copy(
                                    continuityState = current.continuityState.copy(
                                        isOnline = true,
                                        status = OfflineRecoveryStatus.RECONNECTING,
                                        cachedSnapshot = snap,
                                        showingSnapshotShield = true,
                                        statusMessage = "Reconnecting • Updating browser tab..."
                                    )
                                )
                            }
                            WebViewOfflineCacheHelper.runOnMainThread(delayMs = 650L) {
                                if (tabWebViews[tab.id] !== wv) return@runOnMainThread
                                try {
                                    tabMainFrameFailed[tab.id] = false
                                    wv.loadUrl(targetUrl)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                } else {
                    WebViewOfflineCacheHelper.dispatchBrowserOnlineEvent(wv)
                    if (prev.status != OfflineRecoveryStatus.ONLINE) {
                        updateTab(tab.id) { current ->
                            current.copy(
                                continuityState = current.continuityState.copy(
                                    isOnline = true,
                                    status = OfflineRecoveryStatus.RESTORED,
                                    showingSnapshotShield = false,
                                    statusMessage = "Back online • Browser tab ready"
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    fun pinnedTabCount(): Int = tabWebViews.size

    fun isPinnedInRam(): Boolean = tabWebViews.isNotEmpty()

    fun pinnedSinceElapsedMs(): Long = pinnedSinceElapsedMs

    fun hasAnyStateBackup(): Boolean = tabStateBackups.isNotEmpty()

    fun keepTimersRunningAll() {
        tabWebViews.values.forEach { wv ->
            WebViewOfflineCacheHelper.keepTimersAliveWithoutResumingHidden(wv)
        }
    }

    fun flushCookiesAll() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
    }

    fun dispatchKeepAliveHeartbeatAll() {
        tabWebViews.values.forEach { wv ->
            WebViewOfflineCacheHelper.dispatchKeepAliveHeartbeat(wv)
        }
    }

    fun saveAllStateBackups() {
        val entries = tabWebViews.entries.toList()
        if (entries.isEmpty()) return
        WebViewOfflineCacheHelper.runOnMainThread {
            entries.forEach { (tabId, wv) ->
                if (tabWebViews[tabId] === wv) {
                    WebViewOfflineCacheHelper.captureStateBackup(wv)?.let { tabStateBackups[tabId] = it }
                }
            }
        }
    }

    fun detachActivityContextsAll() {
        pageEventCallback = null
        tabWebViews.values.forEach { wv ->
            WebViewOfflineCacheHelper.detachActivityContext(wv)
        }
    }

    fun releaseAllTabsFromRam() {
        saveAllStateBackups()
        pageEventCallback = null
        val entries = tabWebViews.entries.toList()
        tabWebViews.clear()
        pinnedSinceElapsedMs = 0L
        entries.forEach { (tabId, wv) ->
            WebViewOfflineCacheHelper.runOnMainThread {
                try {
                    wv.stopLoading()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
            updateTab(tabId) { it.copy(rendererGeneration = it.rendererGeneration + 1) }
        }
        WorkspaceMemoryKeepAliveCoordinator.notifyWorkspaceTopologyChanged()
    }

    fun applyLagBooster(tabId: String, enabled: Boolean) {
        domLagBoosterActive = enabled
        val target = tabWebViews[tabId] ?: return
        val js = WebViewOfflineCacheHelper.buildLagBoosterScript(
            enabled = enabled,
            styleElementId = "antigravity-pulse-dom-booster",
            cssText = RetainedWebViewManager.LAG_BOOSTER_CSS
        )
        target.post {
            try {
                if (tabWebViews[tabId] === target) {
                    target.evaluateJavascript(js, null)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun clearAllSensitiveBrowsingData(context: Context? = null) {
        val fresh = PulseBrowserTabState(id = "tab_${tabCounter.incrementAndGet()}")
        // Clear tab UI state FIRST so Compose stops drawing any cached snapshot bitmaps before GC.
        _tabs.value = listOf(fresh)
        _activeTabId.value = fresh.id
        syncActiveTabCanGoBack()
        pageEventCallback = null

        val oldViews = tabWebViews.values.toList()
        tabWebViews.clear()
        tabDefaultUserAgents.clear()
        tabLastGoodUrls.clear()
        tabMainFrameFailed.clear()
        tabStateBackups.clear()
        tabPendingRestoreScroll.clear()
        tabLastAccessedAt.clear()
        pinnedSinceElapsedMs = 0L

        WebViewOfflineCacheHelper.runOnMainThread {
            oldViews.forEach { wv ->
                try {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearCache(true)
                    wv.clearHistory()
                    wv.clearFormData()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
        }
        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeSessionCookies(null)
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
            WebStorage.getInstance().deleteAllData()
            context?.let {
                WebViewDatabase.getInstance(it.applicationContext).clearHttpAuthUsernamePassword()
            }
        } catch (_: Exception) {
        }
        WorkspaceMemoryKeepAliveCoordinator.notifyWorkspaceTopologyChanged()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun obtainWebViewForTab(
        context: Context,
        tabId: String,
        domLagBooster: Boolean,
        onPageEvent: (String) -> Unit
    ): WebView {
        domLagBoosterActive = domLagBooster
        pageEventCallback = onPageEvent
        tabLastAccessedAt[tabId] = SystemClock.elapsedRealtime()
        val tabState = _tabs.value.firstOrNull { it.id == tabId } ?: activeTab()

        val webView = tabWebViews[tabId]?.also {
            WebViewOfflineCacheHelper.attachActivityContext(it, context)
        } ?: WebViewOfflineCacheHelper.createDisplayAwareWebView(context).apply {
            try {
                WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
            } catch (_: Exception) {
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(android.graphics.Color.BLACK)
            WebViewOfflineCacheHelper.configureScrollResponsiveWebView(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                } catch (_: Exception) {
                }
            }

            tabDefaultUserAgents[tabId] = settings.userAgentString.orEmpty()
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                saveFormData = false
                setGeolocationEnabled(false)
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    safeBrowsingEnabled = true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    offscreenPreRaster = false
                }
                layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                textZoom = 100
                mediaPlaybackRequiresUserGesture = false
            }
            applyViewportAndUserAgent(tabId, this, desktopMode = tabState.isDesktopMode)

            try {
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                // Isolate general-purpose browsing from third-party cookies so arbitrary websites
                // cannot read or leak first-party workspace sessions (Google/GitHub/Supabase/T3).
                cookieManager.setAcceptThirdPartyCookies(this, false)
            } catch (_: Exception) {
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    super.onProgressChanged(view, newProgress)
                    updateTab(tabId) { it.copy(loadProgress = newProgress.coerceIn(0, 100)) }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    val clean = title?.trim().orEmpty()
                    if (clean.isNotBlank() && !clean.startsWith("http", ignoreCase = true)) {
                        updateTab(tabId) { it.copy(title = clean.take(40)) }
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null) return false
                    val handler = RetainedWebViewManager.onShowFileChooserHandler
                    if (handler != null) {
                        return handler(filePathCallback, fileChooserParams)
                    }
                    filePathCallback.onReceiveValue(null)
                    return false
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    val originUrl = request.origin?.toString().orEmpty()
                    val handler = RetainedWebViewManager.onWebPermissionRequestHandler
                    if (handler != null && RetainedWebViewManager.isSecureMediaOrigin(originUrl)) {
                        handler(request)
                    } else {
                        request.deny()
                    }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                    if (request != null) {
                        RetainedWebViewManager.onWebPermissionRequestCanceled?.invoke(request)
                    }
                }
                // Deliberately do NOT bridge console.log -> OS notifications in general Pulse Browser
                // so arbitrary websites cannot spoof native Android agent or security alerts.
            }

            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                if (RetainedWebViewManager.isSafeHttpUrl(url)) {
                    RetainedWebViewManager.onWebDownloadRequested?.invoke(
                        url,
                        userAgent.orEmpty(),
                        contentDisposition.orEmpty(),
                        mimeType.orEmpty()
                    )
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    return RetainedWebViewManager.interceptUnsafeSubresource(request)
                        ?: super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUrl = request?.url?.toString().orEmpty()
                    return !RetainedWebViewManager.isSafeHttpUrl(targetUrl)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    refreshTabHistoryState(tabId, view)
                    if (!url.isNullOrBlank() && RetainedWebViewManager.isSafeHttpUrl(url)) {
                        tabMainFrameFailed[tabId] = false
                        tabLastGoodUrls[tabId] = url
                        updateTab(tabId) { current ->
                            current.copy(
                                url = url,
                                title = current.title.takeIf { it.isNotBlank() && it != "New Tab" }
                                    ?: hostLabelFromUrl(url)
                            )
                        }
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    refreshTabHistoryState(tabId, view)
                    if (!url.isNullOrBlank() && RetainedWebViewManager.isSafeHttpUrl(url)) {
                        tabLastGoodUrls[tabId] = url
                        updateTab(tabId) { it.copy(url = url) }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true && error != null) {
                        val isOnlineNow = _tabs.value.firstOrNull { it.id == tabId }
                            ?.continuityState?.isOnline ?: true
                        if (WebViewOfflineCacheHelper.isNetworkErrorCode(error.errorCode, isOnlineNow)) {
                            tabMainFrameFailed[tabId] = true
                            updateTab(tabId) { current ->
                                val prev = current.continuityState
                                current.copy(
                                    continuityState = prev.copy(
                                        isOnline = false,
                                        status = OfflineRecoveryStatus.OFFLINE_CACHED,
                                        hadMainFrameError = true,
                                        showingSnapshotShield = true,
                                        statusMessage = if (prev.cachedSnapshot != null) {
                                            "Offline • Holding browser tab until internet returns"
                                        } else {
                                            "Offline • Waiting for internet connection..."
                                        }
                                    )
                                )
                            }
                            WebViewOfflineCacheHelper.applyCacheMode(view, isOnline = false)
                        }
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    handler?.cancel()
                    pageEventCallback?.invoke("Blocked untrusted SSL certificate in Pulse Browser.")
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    val isErrorPage = url.isNullOrBlank() ||
                        url.startsWith("chrome-error:", ignoreCase = true) ||
                        url.startsWith("about:", ignoreCase = true)
                    if (!isErrorPage) {
                        val desktop = _tabs.value.firstOrNull { it.id == tabId }?.isDesktopMode == true
                        if (!desktop) {
                            RetainedWebViewManager.injectMobileLayoutFix(view)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    refreshTabHistoryState(tabId, view)
                    val isErrorPage = url.isNullOrBlank() ||
                        url.startsWith("chrome-error:", ignoreCase = true) ||
                        url.startsWith("about:", ignoreCase = true)
                    val safeUrl = url.orEmpty()
                    if (tabMainFrameFailed[tabId] != true && !isErrorPage && RetainedWebViewManager.isSafeHttpUrl(safeUrl)) {
                        tabLastGoodUrls[tabId] = safeUrl
                        updateTab(tabId) { current ->
                            val prev = current.continuityState
                            val wasRecovering = prev.status == OfflineRecoveryStatus.RECONNECTING || prev.hadMainFrameError
                            current.copy(
                                url = safeUrl,
                                loadProgress = 100,
                                title = view?.title?.trim()?.takeIf { it.isNotBlank() }?.take(40)
                                    ?: hostLabelFromUrl(safeUrl),
                                continuityState = prev.copy(
                                    isOnline = true,
                                    hadMainFrameError = false,
                                    showingSnapshotShield = false,
                                    status = if (wasRecovering) OfflineRecoveryStatus.RESTORED else OfflineRecoveryStatus.ONLINE,
                                    statusMessage = if (wasRecovering) "Back online • Browser tab updated" else ""
                                )
                            )
                        }
                        tabPendingRestoreScroll.remove(tabId)?.let { (sx, sy) ->
                            WebViewOfflineCacheHelper.restoreScrollOffset(view, sx, sy)
                        }
                        captureSnapshotIfHealthy(tabId, view)
                    } else {
                        updateTab(tabId) { it.copy(loadProgress = 100) }
                    }
                    if (!isErrorPage) {
                        val desktop = _tabs.value.firstOrNull { it.id == tabId }?.isDesktopMode == true
                        if (!desktop) {
                            RetainedWebViewManager.injectMobileLayoutFix(view)
                        }
                        applyLagBooster(tabId, domLagBoosterActive)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    val crashedView = view ?: tabWebViews[tabId]
                    if (tabWebViews[tabId] === crashedView) {
                        tabWebViews.remove(tabId)
                    }
                    if (tabWebViews.isEmpty()) {
                        pinnedSinceElapsedMs = 0L
                    }
                    WebViewOfflineCacheHelper.runOnMainThread {
                        try {
                            (crashedView?.parent as? ViewGroup)?.removeView(crashedView)
                            crashedView?.destroy()
                        } catch (_: Exception) {
                        }
                    }
                    updateTab(tabId) { it.copy(rendererGeneration = it.rendererGeneration + 1) }
                    WorkspaceMemoryKeepAliveCoordinator.notifyWorkspaceTopologyChanged()
                    pageEventCallback?.invoke("Browser tab renderer recovered at your last page.")
                    return true
                }
            }

            if (tabWebViews.isEmpty()) {
                pinnedSinceElapsedMs = SystemClock.elapsedRealtime()
            }
            tabWebViews[tabId] = this
            hibernateOldestInactiveTabs(MAX_LIVE_WEBVIEWS)
            WorkspaceMemoryKeepAliveCoordinator.notifyWorkspaceTopologyChanged()
        }

        (webView.parent as? ViewGroup)?.removeView(webView)

        val currentUrl = tabState.url
        if (currentUrl.isNotBlank() && webView.url.isNullOrBlank()) {
            val backup = tabStateBackups[tabId]
            val fallbackUrl = tabLastGoodUrls[tabId]?.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
                ?: currentUrl
            if (backup != null) {
                tabPendingRestoreScroll[tabId] = backup.scrollX to backup.scrollY
                WebViewOfflineCacheHelper.restoreStateBackupOrLoad(webView, backup, fallbackUrl)
            } else {
                webView.loadUrl(fallbackUrl)
            }
        } else {
            applyLagBooster(tabId, domLagBooster)
        }
        return webView
    }

    /**
     * Resolves user input from the browser omnibox into a safe HTTP/HTTPS URL or Google Search query.
     * Returns `null` if the user explicitly supplied a dangerous scheme (`javascript:`, `file:`, etc.).
     */
    fun resolveAddressInput(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return null

        val hasWhitespace = trimmed.any { it.isWhitespace() }
        val isHostWithPort = !hasWhitespace &&
            Regex("^(localhost|([a-zA-Z0-9-]+\\.)+[a-zA-Z0-9-]+):\\d{1,5}(/.*)?$", RegexOption.IGNORE_CASE)
                .matches(trimmed)

        if (!isHostWithPort) {
            val schemeMatch = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):").find(trimmed)
            if (schemeMatch != null) {
                val scheme = schemeMatch.groupValues[1].lowercase()
                return if (scheme == "http" || scheme == "https") {
                    trimmed.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
                } else {
                    // Block javascript:, file:, content:, data:, intent:, etc.
                    null
                }
            }
        }

        if (!hasWhitespace) {
            val isLocalHost = trimmed.startsWith("localhost", ignoreCase = true) ||
                Regex("^(\\d{1,3}\\.){3}\\d{1,3}(:\\d{1,5})?(/.*)?$").matches(trimmed)
            if (isLocalHost) {
                val candidate = "http://$trimmed"
                return candidate.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
            }
            if (trimmed.contains('.')) {
                val candidate = "https://$trimmed"
                return candidate.takeIf { RetainedWebViewManager.isSafeHttpUrl(it) }
            }
        }

        val encoded = try {
            URLEncoder.encode(trimmed, "UTF-8")
        } catch (_: Exception) {
            trimmed.replace(" ", "+")
        }
        return "https://www.google.com/search?q=$encoded"
    }

    private fun hostLabelFromUrl(url: String): String {
        return try {
            Uri.parse(url).host?.removePrefix("www.")?.ifBlank { "Web" } ?: "Web"
        } catch (_: Exception) {
            "Web"
        }
    }
}
