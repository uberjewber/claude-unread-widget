package com.skye.claudeunread

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.glance.color.ColorProvider as DayNight
import androidx.glance.unit.ColorProvider as Solid

private val ClaudeOrange = Color(0xFFD97757)
private val Bg = DayNight(day = Color(0xFFF5F4EE), night = Color(0xFF262624))
private val Card = DayNight(day = Color(0xFFFFFFFF), night = Color(0xFF30302E))
private val Fg = DayNight(day = Color(0xFF1F1E1D), night = Color(0xFFF5F4EE))
private val Muted = DayNight(day = Color(0xFF73726C), night = Color(0xFFA6A39A))
private val StaleCard = DayNight(day = Color(0xFFFBEDE7), night = Color(0xFF3A2E29))
private val Accent = Solid(ClaudeOrange)
private val OnAccent = Solid(Color.White)

/** Row id (chat id for unread rows, "w:<chat id>" for working rows). */
val KeyParam = ActionParameters.Key<String>(OpenChatActivity.EXTRA_KEY)
val ModeParam = ActionParameters.Key<String>(OpenChatActivity.EXTRA_MODE)

class ClaudeUnreadWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        UnreadStore.expireRunning(context)
        val flow = UnreadStore.items(context)
        provideContent {
            val items by flow.collectAsState()
            WidgetBody(items)
        }
    }
}

class ClaudeUnreadWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = ClaudeUnreadWidget()
}

private const val STALE_MS = 12 * 60 * 60 * 1000L

@Composable
private fun WidgetBody(items: List<UnreadItem>) {
    val unread = items.count { !it.working }
    Column(
        GlanceModifier.fillMaxSize().background(Bg).cornerRadius(20.dp).padding(12.dp)
    ) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Image(
                provider = ImageProvider(R.drawable.ic_spark),
                contentDescription = "Open Claude",
                modifier = GlanceModifier.size(24.dp).clickable(
                    actionStartActivity<OpenChatActivity>(
                        actionParametersOf(ModeParam to OpenChatActivity.MODE_APP)
                    )
                ),
            )
            Spacer(GlanceModifier.width(8.dp))
            Text(
                text = "Claude",
                style = TextStyle(color = Fg, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity<MainActivity>()),
            )
            if (unread > 0) {
                Box(
                    GlanceModifier.background(Accent).cornerRadius(10.dp)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        "$unread",
                        style = TextStyle(color = OnAccent, fontSize = 13.sp, fontWeight = FontWeight.Bold),
                    )
                }
                Spacer(GlanceModifier.width(10.dp))
                Text(
                    "Clear",
                    style = TextStyle(color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    modifier = GlanceModifier.clickable(actionRunCallback<ClearAllAction>()),
                )
            }
        }
        Spacer(GlanceModifier.height(8.dp))

        if (items.isEmpty()) {
            Column(
                GlanceModifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("All caught up", style = TextStyle(color = Muted, fontSize = 14.sp))
                Spacer(GlanceModifier.height(10.dp))
                Box(
                    GlanceModifier.background(Accent).cornerRadius(18.dp)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clickable(
                            actionStartActivity<OpenChatActivity>(
                                actionParametersOf(ModeParam to OpenChatActivity.MODE_NEW_CHAT)
                            )
                        )
                ) {
                    Text(
                        "+  New chat",
                        style = TextStyle(color = OnAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                    )
                }
            }
        } else {
            LazyColumn(GlanceModifier.fillMaxSize()) {
                items(items, itemId = { it.id.hashCode().toLong() }) { item -> ItemRow(item) }
            }
        }
    }
}

@Composable
private fun ItemRow(item: UnreadItem) {
    val ctx = LocalContext.current
    val stale = !item.working && System.currentTimeMillis() - item.firstTime > STALE_MS
    Column(GlanceModifier.fillMaxWidth().padding(bottom = 6.dp)) {
        Row(
            GlanceModifier.fillMaxWidth().background(if (stale) StaleCard else Card).cornerRadius(12.dp)
                .padding(10.dp)
                .clickable(actionStartActivity<OpenChatActivity>(actionParametersOf(KeyParam to item.id))),
            verticalAlignment = Alignment.Top,
        ) {
            Column(GlanceModifier.defaultWeight()) {
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        item.title,
                        maxLines = 1,
                        style = TextStyle(color = Fg, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                        modifier = GlanceModifier.defaultWeight(),
                    )
                    if (item.count > 1) {
                        Spacer(GlanceModifier.width(6.dp))
                        Text(
                            "×${item.count}",
                            style = TextStyle(color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold),
                        )
                    }
                    Spacer(GlanceModifier.width(6.dp))
                    if (item.working) {
                        Text(
                            when {
                                item.id.startsWith("r:") -> "Running · since ${formatTime(ctx, item.firstTime)}"
                                item.progress >= 0 -> "Working ${item.progress}%"
                                else -> "Working…"
                            },
                            style = TextStyle(color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold),
                        )
                    } else {
                        Text(
                            formatTime(ctx, item.time),
                            style = if (stale) TextStyle(color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            else TextStyle(color = Muted, fontSize = 11.sp),
                        )
                    }
                }
                if (item.text.isNotBlank()) {
                    Text(item.text, maxLines = 2, style = TextStyle(color = Muted, fontSize = 13.sp))
                }
            }
            // Notification-backed working rows can't be dismissed; screen-detected running rows can.
            if (!item.working || item.id.startsWith("r:")) {
                Spacer(GlanceModifier.width(6.dp))
                Image(
                    provider = ImageProvider(R.drawable.ic_close),
                    contentDescription = "Dismiss",
                    colorFilter = ColorFilter.tint(Muted),
                    modifier = GlanceModifier.size(20.dp)
                        .clickable(actionRunCallback<DismissAction>(actionParametersOf(KeyParam to item.id))),
                )
            }
        }
    }
}

/** Absolute time so it never goes stale between widget redraws. */
private fun formatTime(ctx: Context, t: Long): String =
    if (DateUtils.isToday(t)) DateFormat.getTimeFormat(ctx).format(Date(t))
    else SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(t))

class DismissAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        parameters[KeyParam]?.let { markHandled(context, it) }
        ClaudeUnreadWidget().updateAll(context)
    }
}

class ClearAllAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        UnreadStore.clearUnread(context).forEach { cancelInShade(it) }
        ClaudeUnreadWidget().updateAll(context)
    }
}

/** Removes the row from the widget and pulls its notifications out of the shade. */
fun markHandled(context: Context, rowId: String) {
    UnreadStore.remove(context, rowId)?.let { cancelInShade(it) }
}

private fun cancelInShade(item: UnreadItem) {
    item.notifKeys.forEach { key ->
        ClaudeNotificationListener.contentIntents.remove(key)
        runCatching { ClaudeNotificationListener.instance?.cancelNotification(key) }
    }
}
