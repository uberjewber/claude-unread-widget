package com.skye.claudeunread

import android.app.Notification
import android.app.PendingIntent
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
        // Pick up anything already sitting in the shade.
        activeNotifications?.filter { isClaude(it) && isMessage(it) }?.forEach { capture(it) }
        refreshWidget()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        UnreadStore.notePackage(this, sbn.packageName)
        if (!isClaude(sbn) || !isMessage(sbn)) return
        capture(sbn)
        refreshWidget()
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification,
        rankingMap: RankingMap,
        reason: Int,
    ) {
        if (!isClaude(sbn)) return
        // Swipe / clear-all = dismissed. Click / app-cancel = you opened that chat (answered).
        // Anything else (timeout, snooze, reboot, app update) keeps the item outstanding.
        if (reason in CLEAR_REASONS) {
            contentIntents.remove(sbn.key)
            if (UnreadStore.remove(this, sbn.key)) refreshWidget()
        }
    }

    private fun capture(sbn: StatusBarNotification) {
        val n = sbn.notification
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

        if (title.isBlank() && text.isBlank()) return

        n.contentIntent?.let { contentIntents[sbn.key] = it }
        UnreadStore.upsert(this, UnreadItem(sbn.key, title, text, sbn.postTime))
    }

    private fun refreshWidget() {
        scope.launch { runCatching { ClaudeUnreadWidget().updateAll(applicationContext) } }
    }

    companion object {
        /** Matches the Claude app (com.anthropic.claude) and any future Anthropic app. */
        fun isClaude(sbn: StatusBarNotification) =
            sbn.packageName == CLAUDE_PACKAGE || sbn.packageName.startsWith("com.anthropic.")

        private fun isMessage(sbn: StatusBarNotification): Boolean {
            val f = sbn.notification.flags
            return f and Notification.FLAG_GROUP_SUMMARY == 0 &&
                f and Notification.FLAG_ONGOING_EVENT == 0 &&
                f and Notification.FLAG_FOREGROUND_SERVICE == 0
        }

        private val CLEAR_REASONS = setOf(
            NotificationListenerService.REASON_CANCEL,                // swiped away
            NotificationListenerService.REASON_CANCEL_ALL,            // "Clear all" in the shade
            NotificationListenerService.REASON_CLICK,                 // tapped -> opened the chat
            NotificationListenerService.REASON_APP_CANCEL,            // Claude cleared it (chat viewed in app)
            NotificationListenerService.REASON_APP_CANCEL_ALL,
            NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED // group swiped away
        )

        const val CLAUDE_PACKAGE = "com.anthropic.claude"

        /** Claude's own tap action for each notification, so the widget can open the exact chat. */
        val contentIntents = ConcurrentHashMap<String, PendingIntent>()

        @Volatile var instance: ClaudeNotificationListener? = null
    }
}
