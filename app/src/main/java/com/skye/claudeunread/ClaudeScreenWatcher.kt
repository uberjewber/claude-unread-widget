package com.skye.claudeunread

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Watches the Claude app's screen only (packageNames in accessibility_config.xml).
 * When a chat whose title matches an unread row is open in the header area for [DWELL_MS],
 * that row is cleared. Nothing on screen is stored except the last few header strings,
 * kept in memory for the diagnostics card.
 */
class ClaudeScreenWatcher : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val scanRunnable = Runnable { scan() }

    private var candidateId: String? = null
    private var candidateSince = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (!pkg.startsWith("com.anthropic.")) return
        handler.removeCallbacks(scanRunnable)
        handler.postDelayed(scanRunnable, DEBOUNCE_MS)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    private fun scan() {
        val root = rootInActiveWindow ?: return reset()
        if (root.packageName?.toString()?.startsWith("com.anthropic.") != true) return reset()

        val headers = headerTexts(root)
        lastHeaders.value = headers.take(6)

        val rows = UnreadStore.items(this).value.filter { !it.working && !isGeneric(it.title) }
        val matches = rows.filter { row -> headers.any { titleMatches(it, row.title) } }

        // Exactly one chat matched; several matches means a list of chats, not an open chat.
        if (matches.size != 1) return reset()
        val id = matches[0].id
        val now = System.currentTimeMillis()
        if (candidateId != id) {
            candidateId = id
            candidateSince = now
            handler.postDelayed(scanRunnable, DWELL_MS + 100)
            return
        }
        if (now - candidateSince >= DWELL_MS) {
            markHandled(this, id)
            lastCleared.value = matches[0].title
            reset()
            scope.launch { runCatching { ClaudeUnreadWidget().updateAll(applicationContext) } }
        }
    }

    private fun reset() {
        candidateId = null
    }

    /** Text in the top quarter of the screen that isn't inside a scrolling list (i.e. toolbar/title). */
    private fun headerTexts(root: AccessibilityNodeInfo): List<String> {
        val limit = resources.displayMetrics.heightPixels * 0.25
        val out = mutableListOf<String>()
        var visited = 0
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo, inList: Boolean, depth: Int) {
            if (visited++ > MAX_NODES || depth > MAX_DEPTH) return
            val cls = node.className?.toString().orEmpty()
            val listy = inList || node.collectionInfo != null ||
                cls.contains("RecyclerView") || cls.contains("ListView")
            if (!listy) {
                node.getBoundsInScreen(rect)
                if (rect.top < limit && rect.bottom > 0) {
                    (node.text ?: node.contentDescription)?.toString()?.trim()
                        ?.takeIf { it.length in 2..200 }?.let { out += it }
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, listy, depth + 1) }
        }
        walk(root, false, 0)
        return out.distinct()
    }

    companion object {
        private const val DEBOUNCE_MS = 600L
        private const val DWELL_MS = 2000L
        private const val MAX_NODES = 800
        private const val MAX_DEPTH = 40

        /** Diagnostics only, in memory. */
        val lastHeaders = MutableStateFlow<List<String>>(emptyList())
        val lastCleared = MutableStateFlow<String?>(null)

        private fun norm(s: String) = s.trim().trimEnd('…', '.').lowercase()

        private fun isGeneric(title: String) = norm(title) in setOf("claude", "")

        fun titleMatches(screen: String, title: String): Boolean {
            val a = norm(screen); val b = norm(title)
            if (a.isEmpty() || b.isEmpty()) return false
            if (a == b) return true
            // Ellipsized header text: "Duct sizing for the…" vs full title
            return screen.trim().endsWith("…") && a.length >= 8 && b.startsWith(a)
        }

        fun isEnabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, ClaudeScreenWatcher::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}
