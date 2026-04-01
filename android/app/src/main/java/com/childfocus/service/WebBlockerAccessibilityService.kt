package com.childfocus.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility service that monitors browser URL bars across ALL major Android browsers
 * and blocks any site matching the parent-configured blocked list.
 *
 * Supported browsers (package names monitored):
 *  - Chrome, Chrome Beta, Chrome Dev, Chrome Canary
 *  - Firefox, Firefox Beta, Firefox Nightly
 *  - Samsung Internet
 *  - Opera, Opera Mini, Opera GX
 *  - Brave
 *  - Microsoft Edge
 *  - DuckDuckGo
 *  - UC Browser
 *  - Vivaldi
 *  - Kiwi Browser
 *  - Dolphin Browser
 */
class WebBlockerAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "WebBlocker"

        /** All browser packages we monitor */
        val BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "org.mozilla.firefox",
            "org.mozilla.firefox_beta",
            "org.mozilla.fenix",          // Firefox Nightly
            "org.mozilla.focus",          // Firefox Focus
            "com.sec.android.app.sbrowser", // Samsung Internet
            "com.opera.browser",
            "com.opera.mini.native",
            "com.opera.gx",
            "com.brave.browser",
            "com.microsoft.emmx",         // Edge
            "com.duckduckgo.mobile.android",
            "com.UCMobile.intl",
            "com.uc.browser.en",
            "com.vivaldi.browser",
            "com.kiwibrowser.browser",
            "mobi.mgeek.TunnyBrowser",    // Dolphin
            "com.android.browser",        // AOSP browser
            "org.chromium.chrome",
        )

        /** Node view IDs known to hold the URL in various browsers */
        private val URL_BAR_IDS = setOf(
            "url_bar",
            "url_field",
            "url",
            "address_bar",
            "omnibox",
            "mozac_browser_toolbar_url_view",   // Firefox/Fenix
            "browser_toolbar_url",
            "location_bar_edit_text",
            "search_text",
            "aw_edit_url_bar",
            "url_bar_title",
        )

        /** Overlay activity intent action */
        const val ACTION_SHOW_BLOCKED = "com.childfocus.action.SHOW_BLOCKED_OVERLAY"
        const val EXTRA_BLOCKED_URL   = "blocked_url"
    }

    // Debounce: don't fire repeatedly for same URL
    private var lastCheckedUrl: String = ""
    private var lastBlockedUrl: String = ""
    private var lastBlockTime: Long    = 0L
    private val BLOCK_DEBOUNCE_MS     = 1500L

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                         AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 100
            packageNames = BROWSER_PACKAGES.toTypedArray()
        }
        serviceInfo = info
        Log.d(TAG, "WebBlockerAccessibilityService connected — monitoring ${BROWSER_PACKAGES.size} browsers")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in BROWSER_PACKAGES) return

        val rootNode = rootInActiveWindow ?: return
        try {
            val url = extractUrl(rootNode) ?: return
            if (url == lastCheckedUrl) return
            lastCheckedUrl = url

            Log.d(TAG, "Browser URL detected [$pkg]: $url")

            if (WebBlockerManager.isBlocked(applicationContext, url)) {
                val now = System.currentTimeMillis()
                if (url == lastBlockedUrl && (now - lastBlockTime) < BLOCK_DEBOUNCE_MS) return
                lastBlockedUrl = url
                lastBlockTime  = now

                Log.w(TAG, "BLOCKING URL: $url")
                showBlockedOverlay(url)
                navigateBack()
            }
        } finally {
            rootNode.recycle()
        }
    }

    /** Traverses the accessibility tree to find a URL bar node and return its text. */
    private fun extractUrl(root: AccessibilityNodeInfo): String? {
        // Strategy 1: look by known resource-id fragments
        for (idFragment in URL_BAR_IDS) {
            val nodes = root.findAccessibilityNodeInfosByViewId(
                "${root.packageName}:id/$idFragment"
            )
            for (node in nodes) {
                val text = node.text?.toString()?.takeIf { it.isNotBlank() }
                node.recycle()
                if (text != null && looksLikeUrl(text)) return text
            }
        }

        // Strategy 2: BFS for EditText nodes containing a URL-like string
        return bfsForUrl(root)
    }

    private fun bfsForUrl(root: AccessibilityNodeInfo): String? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()
            if (text != null && looksLikeUrl(text) &&
                node.className?.contains("EditText", ignoreCase = true) == true) {
                return text
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun looksLikeUrl(text: String): Boolean {
        val t = text.trim().lowercase()
        return t.contains('.') && !t.contains(' ') &&
               (t.startsWith("http") || t.startsWith("www.") || t.matches(Regex("^[a-z0-9][a-z0-9\\-_.]+\\.[a-z]{2,}.*")))
    }

    private fun showBlockedOverlay(url: String) {
        val intent = Intent(ACTION_SHOW_BLOCKED).apply {
            putExtra(EXTRA_BLOCKED_URL, url)
            setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Launch the blocked screen activity
        val activityIntent = Intent(applicationContext, BlockedWebActivity::class.java).apply {
            putExtra(EXTRA_BLOCKED_URL, url)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(activityIntent)
    }

    private fun navigateBack() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    override fun onInterrupt() {
        Log.d(TAG, "WebBlockerAccessibilityService interrupted")
    }
}
