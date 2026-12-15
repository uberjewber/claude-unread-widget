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
 * Reads the Claude app's screen only. Other apps' events are used for one thing: noticing that you
 * switched away from Claude (window change), and they're otherwise ignored.
 *
 *  1. Clears an unread row when that chat stays open in Claude for [DWELL_MS].
 *  2. Tracks whether the open chat is still generating (a "Stop" button is on screen). If you leave
 *     Claude mid-reply, the chat gets a "Running" row until its reply notification arrives.
 *
 * Nothing on screen is stored except a few header/button labels kept in memory for diagnostics.
 */
class ClaudeScreenWatcher : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val scanRunnable = Runnable { scan() }
    private val expireRunnable = Runnable { if (UnreadStore.expireRunning(this)) refresh() }

    private var inClaude = false
    private var lastScanAt = 0L
    private var sentAt = 0L
    private var lastTitle: String? = null
    private var lastGenerating = false

    private var candidateId: String? = null
    private var candidateSince = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.startsWith("com.anthropic.")) {
            inClaude = true
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && isSendClick(event)) {
                sentAt = System.currentTimeMillis()
                lastState.value = "Send tapped${lastTitle?.let { " in \"$it\"" } ?: ""}"
            }
            // Scan right away (throttled), plus once more after things settle, so a quick
            // send-then-leave still sees the Stop button.
            val now = System.currentTimeMillis()
            handler.removeCallbacks(scanRunnable)
            if (now - lastScanAt >= THROTTLE_MS) scan()
            handler.postDelayed(scanRunnable, THROTTLE_MS)
            return
        }
        // Another app came to the front (ignore the notification shade / system overlays).
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && inClaude && pkg !in OVERLAY_PKGS) {
            inClaude = false
            onLeftClaude()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    private fun onLeftClaude() {
        handler.removeCallbacks(scanRunnable)
        candidateId = null
        val title = lastTitle
        // Running if the Stop button was showing, or you tapped Send moments ago (Claude can take a
        // second or two to show Stop, and you may already be gone by then).
        val justSent = System.currentTimeMillis() - sentAt < SEND_WINDOW_MS
        sentAt = 0L
        if ((lastGenerating || justSent) && title != null) {
            UnreadStore.markRunning(this, title, System.currentTimeMillis())
            handler.removeCallbacks(expireRunnable)
            handler.postDelayed(expireRunnable, UnreadStore.RUNNING_TIMEOUT_MS + 1000)
            refresh()
        }
    }

    private fun scan() {
        lastScanAt = System.currentTimeMillis()
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString()?.startsWith("com.anthropic.") != true) return

        val screen = inspect(root)
        lastHeaders.value = screen.headers.map { it.text }.take(6)
        lastButtons.value = screen.buttons.take(12)

        val rows = UnreadStore.items(this).value.filter { !it.working && !isGeneric(it.title) }
        val matches = rows.filter { row -> screen.headers.any { titleMatches(it.text, row.title) } }

        // Chat title: a matching row if exactly one, else the first plain (non-button) header text.
        val title = matches.singleOrNull()?.title
            ?: screen.headers.firstOrNull { !it.clickable && !isGeneric(it.text) && it.text.length >= 3 }?.text
        lastTitle = title
        lastGenerating = screen.stopLabel != null
        lastState.value = when {
            title == null -> "No chat title found"
            lastGenerating -> "\"$title\" generating (saw \"${screen.stopLabel}\")"
            else -> "\"$title\" idle"
        }
        if (title != null && UnreadStore.clearRunning(this, title)) refresh()

        // Chat list: rows with a running indicator get a Running row; rows without one clear theirs.
        val listRows = screen.listRows.filter { it.title.length <= 100 && !isGeneric(it.title) }
        lastListRows.value = listRows.take(8).map { r ->
            (if (r.running) "⏳ " else "") + r.title + if (r.markers.isEmpty()) "" else "  [${r.markers.joinToString()}]"
        }
        if (listRows.size >= 2) {
            val now = System.currentTimeMillis()
            var changed = false
            listRows.forEach { r ->
                // Only mark from a list screen (no open-chat title), so a reply streaming in an open
                // chat's message list can't be mistaken for a chat-list row.
                if (r.running && title == null) changed = UnreadStore.markRunning(this, r.title, now) || changed
                else if (!r.running) changed = UnreadStore.clearRunning(this, r.title) || changed
            }
            if (changed) refresh()
        }

        // Unread clearing: exactly one chat matched; several means a list of chats, not an open chat.
        if (matches.size != 1) { candidateId = null; return }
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
            candidateId = null
            refresh()
        }
    }

    private fun isSendClick(event: AccessibilityEvent): Boolean {
        val labels = buildList {
            event.contentDescription?.let { add(it.toString()) }
            event.text?.forEach { add(it.toString()) }
            event.source?.let { n ->
                n.contentDescription?.let { add(it.toString()) }
                n.text?.let { add(it.toString()) }
            }
        }
        return labels.any { SEND.matches(it.trim()) }
    }

    private fun refresh() {
        scope.launch { runCatching { ClaudeUnreadWidget().updateAll(applicationContext) } }
    }

    private data class Header(val text: String, val clickable: Boolean)
    private class ListRow(val title: String, val running: Boolean, val markers: List<String>)
    private class Screen(
        val headers: List<Header>, val buttons: List<String>, val stopLabel: String?, val listRows: List<ListRow>,
    )

    /**
     * Headers: text in the top quarter of the screen outside scrolling lists (toolbar/title).
     * Buttons: labels of clickable nodes outside scrolling lists (composer, toolbar).
     */
    private fun inspect(root: AccessibilityNodeInfo): Screen {
        val limit = resources.displayMetrics.heightPixels * 0.25
        val headers = mutableListOf<Header>()
        val buttons = mutableListOf<String>()
        var stop: String? = null
        val rows = mutableListOf<ListRow>()
        var visited = 0
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo, inList: Boolean, depth: Int) {
            if (visited++ > MAX_NODES || depth > MAX_DEPTH) return
            val cls = node.className?.toString().orEmpty()
            val listy = inList || node.collectionInfo != null ||
                cls.contains("RecyclerView") || cls.contains("ListView")
            if (listy && node.isClickable) {
                // A clickable item inside a list: summarize it as one row and don't descend further.
                listRow(node)?.let { rows += it }
                return
            }
            if (!listy) {
                val label = (node.text ?: node.contentDescription)?.toString()?.trim()
                    ?.takeIf { it.length in 2..200 }
                if (label != null) {
                    node.getBoundsInScreen(rect)
                    if (rect.top < limit && rect.bottom > 0) headers += Header(label, node.isClickable)
                    if (node.isClickable) {
                        buttons += label
                        if (stop == null && STOP.containsMatchIn(label)) stop = label
                    }
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, listy, depth + 1) }
        }
        walk(root, false, 0)
        return Screen(headers.distinct(), buttons.distinct(), stop, rows.distinctBy { it.title })
    }

    /** First text in the row is its title; a progress view or a "generating"-style label marks it running. */
    private fun listRow(row: AccessibilityNodeInfo): ListRow? {
        var title: String? = null
        val markers = mutableListOf<String>()
        var running = false
        var visited = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (visited++ > 60 || depth > 12) return
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("ProgressBar") || node.rangeInfo != null) {
                running = true; markers += cls.substringAfterLast('.').ifEmpty { "progress" }
            }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { d ->
                if (RUNNING_DESC.containsMatchIn(d)) running = true
                if (d.length <= 40) markers += "\"$d\""
            }
            if (title == null) node.text?.toString()?.trim()?.takeIf { it.length >= 2 }?.let { title = it }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(row, 0)
        return title?.let { ListRow(it, running, markers.distinct().take(4)) }
    }

    companion object {
        private const val THROTTLE_MS = 250L
        private const val SEND_WINDOW_MS = 10_000L
        private val SEND = Regex("(?i)^send( message)?$")
        private const val DWELL_MS = 2000L
        private const val MAX_NODES = 800
        private const val MAX_DEPTH = 40

        private val STOP = Regex("(?i)\\bstop\\b")
        private val RUNNING_DESC = Regex("(?i)(generat|respond|running|in progress|working|thinking|streaming|loading)")
        private val OVERLAY_PKGS = setOf("com.android.systemui", "android")

        /** Diagnostics only, in memory. */
        val lastHeaders = MutableStateFlow<List<String>>(emptyList())
        val lastButtons = MutableStateFlow<List<String>>(emptyList())
        val lastState = MutableStateFlow("—")
        val lastListRows = MutableStateFlow<List<String>>(emptyList())
        val lastCleared = MutableStateFlow<String?>(null)

        private val GENERIC = Regex(
            "(?i)^(claude|new chat|chats|recents|starred|all chats|history|projects|artifacts|search|menu|open menu|back|navigate up|more options|" +
                "share|settings|(claude )?(opus|sonnet|haiku|fable|mythos)\\b.*)$"
        )

        private fun isGeneric(title: String) = UnreadStore.normTitle(title).let { it.isEmpty() || GENERIC.matches(it) }

        fun titleMatches(screen: String, title: String): Boolean {
            val a = UnreadStore.normTitle(screen); val b = UnreadStore.normTitle(title)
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
