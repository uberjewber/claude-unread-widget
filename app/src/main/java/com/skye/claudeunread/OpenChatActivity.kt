package com.skye.claudeunread

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

/**
 * Widget row tap lands here (an activity launch from a widget is always allowed), then we
 * fire Claude's own notification PendingIntent from the foreground so it opens that exact chat.
 * Falls back to just opening the Claude app if the intent isn't available (e.g. after a reboot).
 */
class OpenChatActivity : Activity() {

    @OptIn(DelicateCoroutinesApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent.getStringExtra(EXTRA_MODE)) {
            MODE_APP -> { launchClaude(); finish(); return }
            MODE_NEW_CHAT -> { startNewChat(); finish(); return }
        }
        val rowId = intent.getStringExtra(EXTRA_KEY)
        val item = rowId?.let { id -> UnreadStore.items(this).value.find { it.id == id } }
        // Newest notification for that chat that still has Claude's tap action.
        val pi = item?.notifKeys?.asReversed()?.firstNotNullOfOrNull { ClaudeNotificationListener.contentIntents[it] }

        val opened = pi != null && sendPending(pi)
        if (!opened) launchClaude()

        // Opening a chat from the widget counts as "answered"; working rows stay until the task ends.
        if (rowId != null && item?.working != true) {
            markHandled(this, rowId)
            val app = applicationContext
            GlobalScope.launch(Dispatchers.Default) { runCatching { ClaudeUnreadWidget().updateAll(app) } }
        }
        finish()
    }

    private fun launchClaude() {
        packageManager.getLaunchIntentForPackage(ClaudeNotificationListener.CLAUDE_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?.let { runCatching { startActivity(it) } }
    }

    /** Opens claude.ai/new in the Claude app (it handles claude.ai links); falls back to the app. */
    private fun startNewChat() {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse("https://claude.ai/new"))
            .setPackage(ClaudeNotificationListener.CLAUDE_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(view) }.isFailure) launchClaude()
    }

    private fun sendPending(pi: PendingIntent): Boolean = try {
        if (Build.VERSION.SDK_INT >= 34) {
            @Suppress("DEPRECATION")
            val opts = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            pi.send(this, 0, null, null, null, null, opts.toBundle())
        } else {
            pi.send()
        }
        true
    } catch (e: PendingIntent.CanceledException) {
        false
    }

    companion object {
        const val EXTRA_KEY = "notification_key"
        const val EXTRA_MODE = "mode"
        const val MODE_APP = "app"
        const val MODE_NEW_CHAT = "new_chat"
    }
}
