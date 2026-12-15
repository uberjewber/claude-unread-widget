package com.skye.claudeunread

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class ClaudeNotificationListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onListenerConnected() {
        instance = this
        connected.value = true
        // Working rows only make sense while their ongoing notification exists; rebuild them.
        UnreadStore.clearWorking(this)
        activeNotifications?.filter { isClaude(it) }?.forEach { handlePosted(it) }
        refreshWidget()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        connected.value = false
        // Ask the system to bind us again (it doesn't always do this on its own after an update).
        runCatching { requestRebind(ComponentName(this, ClaudeNotificationListener::class.java)) }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        UnreadStore.notePackage(this, sbn.packageName)
        if (!isClaude(sbn)) return
        val changed = handlePosted(sbn)
        val n = sbn.notification
        lastClaude.value = "${java.text.DateFormat.getTimeInstance().format(java.util.Date())}: " +
            "\"${n.extras.getCharSequence(Notification.EXTRA_TITLE) ?: ""}\" " +
            "ongoing=${isOngoing(sbn)} category=${n.category} → " + if (changed) "added" else "skipped"
        if (changed) refreshWidget()
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification,
        rankingMap: RankingMap,
        reason: Int,
    ) {
        if (!isClaude(sbn)) return
        val removed = if (isOngoing(sbn)) {
            // Task finished or stopped. If Claude posts a "done" notification, it becomes an unread row.
            UnreadStore.removeByNotifKey(this, sbn.key, workingOnly = true)
        } else if (reason in CLEAR_REASONS) {
            // Opening any notification for a chat counts as answering the whole chat.
            UnreadStore.removeByNotifKey(this, sbn.key, workingOnly = false)
        } else null
        removed?.notifKeys?.forEach { contentIntents.remove(it) }
        if (removed != null) refreshWidget()
    }

    /** Returns true if the store changed. */
    private fun handlePosted(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false
        val ongoing = isOngoing(sbn)
        if (ongoing && isMediaOrCall(n)) return false // e.g. voice mode

        val ex = n.extras
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)

        val title = (style?.conversationTitle
            ?: ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)
            ?: "Claude").toString().trim()

        val text = (style?.messages?.lastOrNull()?.text
            ?: ex.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: ex.getCharSequence(Notification.EXTRA_TEXT)
            ?: "").toString().trim()

        if (title.isBlank() && text.isBlank()) return false

        // Conversation notifications carry a per-chat shortcut id; otherwise fall back to the title.
        val chatId = n.shortcutId?.takeIf { it.isNotBlank() }?.let { "s:$it" } ?: "t:$title"

        n.contentIntent?.let { contentIntents[sbn.key] = it }

        if (ongoing) {
            val max = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val indeterminate = ex.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            val progress = if (max > 0 && !indeterminate)
                (ex.getInt(Notification.EXTRA_PROGRESS, 0) * 100 / max).coerceIn(0, 100) else -1
            UnreadStore.upsertWorking(this, chatId, sbn.key, title, text, sbn.postTime, progress)
        } else {
            UnreadStore.addUnread(this, chatId, sbn.key, title, text, sbn.postTime)
        }
        return true
    }

    private fun refreshWidget() {
        scope.launch { runCatching { ClaudeUnreadWidget().updateAll(applicationContext) } }
    }

    companion object {
        /** Matches the Claude app (com.anthropic.claude) and any future Anthropic app. */
        fun isClaude(sbn: StatusBarNotification) =
            sbn.packageName == CLAUDE_PACKAGE || sbn.packageName.startsWith("com.anthropic.")

        private fun isOngoing(sbn: StatusBarNotification): Boolean {
            val f = sbn.notification.flags
            return f and Notification.FLAG_ONGOING_EVENT != 0 || f and Notification.FLAG_FOREGROUND_SERVICE != 0
        }

        private fun isMediaOrCall(n: Notification) =
            n.category in setOf(
                Notification.CATEGORY_CALL,
                Notification.CATEGORY_TRANSPORT,
                Notification.CATEGORY_NAVIGATION,
            ) || n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)

        // Swiping a notification away (or Clear all) only clears the shade; the widget keeps
        // the row until the chat is actually opened, or it's cleared from the widget.
        private val CLEAR_REASONS = setOf(
            NotificationListenerService.REASON_CLICK,          // tapped -> opened the chat
            NotificationListenerService.REASON_APP_CANCEL,     // Claude cleared it (chat viewed in app)
            NotificationListenerService.REASON_APP_CANCEL_ALL,
        )

        const val CLAUDE_PACKAGE = "com.anthropic.claude"

        /** Claude's own tap action for each notification key, so the widget can open the exact chat. */
        val contentIntents = ConcurrentHashMap<String, PendingIntent>()

        @Volatile var instance: ClaudeNotificationListener? = null

        /** Diagnostics, in memory. */
        val connected = kotlinx.coroutines.flow.MutableStateFlow(false)
        val lastClaude = kotlinx.coroutines.flow.MutableStateFlow("none since app start")

        /** Forces Android to re-bind the listener: request, then toggle the component as a fallback. */
        fun forceRebind(ctx: Context) {
            val cn = ComponentName(ctx, ClaudeNotificationListener::class.java)
            runCatching { requestRebind(cn) }
            val pm = ctx.packageManager
            runCatching {
                pm.setComponentEnabledSetting(cn, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                pm.setComponentEnabledSetting(cn, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
