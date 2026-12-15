package com.skye.claudeunread

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val granted = mutableStateOf(false)
    private val a11yOn = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AppTheme { SetupScreen() } }
    }

    override fun onResume() {
        super.onResume()
        granted.value = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        a11yOn.value = ClaudeScreenWatcher.isEnabled(this)
        Updater.checkAndInstall(this)
        // Permission granted but not bound (common right after installing an update): reconnect.
        if (granted.value && !ClaudeNotificationListener.connected.value) {
            ClaudeNotificationListener.forceRebind(this)
        }
    }

    private fun openListenerSettings() {
        val intent = if (Build.VERSION.SDK_INT >= 30) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, ClaudeNotificationListener::class.java).flattenToString()
            )
        } else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        runCatching { startActivity(intent) }
            .onFailure { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    }

    private fun openAppInfo() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
    }

    @Composable
    private fun SetupScreen() {
        val scope = rememberCoroutineScope()
        val items by UnreadStore.items(this).collectAsState()
        val pkgs by UnreadStore.recentPackages(this).collectAsState()
        val hasAccess by granted
        val hasA11y by a11yOn
        val listening by ClaudeNotificationListener.connected.collectAsState()
        val lastNotif by ClaudeNotificationListener.lastClaude.collectAsState()
        val updateStatus by Updater.status.collectAsState()
        val headers by ClaudeScreenWatcher.lastHeaders.collectAsState()
        val lastCleared by ClaudeScreenWatcher.lastCleared.collectAsState()
        val watchState by ClaudeScreenWatcher.lastState.collectAsState()
        val buttons by ClaudeScreenWatcher.lastButtons.collectAsState()
        val listRows by ClaudeScreenWatcher.lastListRows.collectAsState()
        val claudeInstalled =
            packageManager.getLaunchIntentForPackage(ClaudeNotificationListener.CLAUDE_PACKAGE) != null

        fun refresh() = scope.launch { ClaudeUnreadWidget().updateAll(applicationContext) }

        Scaffold { pad ->
            Column(
                Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Claude Unread", style = MaterialTheme.typography.headlineMedium)

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Updates", fontWeight = FontWeight.Bold)
                        Text("Installed build #${Updater.currentBuild(this@MainActivity)}")
                        Text(updateStatus, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { Updater.checkAndInstall(this@MainActivity, force = true) }) {
                                Text("Check now")
                            }
                            if (!packageManager.canRequestPackageInstalls()) {
                                OutlinedButton(onClick = {
                                    startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                            Uri.parse("package:$packageName"),
                                        )
                                    )
                                }) { Text("Allow installs") }
                            }
                        }
                    }
                }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Setup", fontWeight = FontWeight.Bold)
                        Text(if (hasAccess) "✅ Notification access granted" else "❌ Notification access needed")
                        if (hasAccess) {
                            Text(if (listening) "✅ Listener connected" else "❌ Listener not connected")
                            if (!listening) {
                                OutlinedButton(onClick = { ClaudeNotificationListener.forceRebind(this@MainActivity) }) {
                                    Text("Reconnect listener")
                                }
                            }
                        }
                        Text(if (claudeInstalled) "✅ Claude app found" else "⚠️ Claude app not found")
                        if (!hasAccess) {
                            Button(onClick = { openListenerSettings() }) { Text("Grant notification access") }
                            Text(
                                "If the toggle is greyed out (\"Restricted setting\"), open App info → ⋮ menu → " +
                                    "Allow restricted settings, then come back and try again.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(onClick = { openAppInfo() }) { Text("Open App info") }
                        }
                        Text(
                            if (hasA11y) "✅ Chat detection on" else "⚪ Chat detection off (optional)"
                        )
                        if (!hasA11y) {
                            Text(
                                "Clears a chat when you open it inside Claude (even if you swiped its notification away) and shows " +
                                    "\"Running\" for chats you leave mid-reply. Reads only Claude's screen; nothing is stored. " +
                                    "Settings → Accessibility → Claude Unread → turn on.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(onClick = {
                                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }) { Text("Open Accessibility settings") }
                        }
                        Text(
                            "Then long-press your home screen → Widgets → Claude Unread.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Outstanding (${items.count { !it.working }})", fontWeight = FontWeight.Bold)
                        if (items.isEmpty()) Text("Nothing outstanding.")
                        items.forEach {
                            Column {
                                Text(
                                    (if (it.working) "⏳ " else "") + it.title +
                                        (if (it.count > 1) "  ×${it.count}" else ""),
                                    fontWeight = FontWeight.SemiBold, maxLines = 1,
                                )
                                if (it.text.isNotBlank()) {
                                    Text(it.text, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                val now = System.currentTimeMillis()
                                UnreadStore.addUnread(
                                    this@MainActivity, "test", "test:$now", "Test chat",
                                    "This is a sample message to preview the widget.", now,
                                )
                                refresh()
                            }) { Text("Add test item") }
                            OutlinedButton(onClick = { UnreadStore.clearAll(this@MainActivity); refresh() }) {
                                Text("Clear all")
                            }
                        }
                    }
                }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Diagnostics: notifications", fontWeight = FontWeight.Bold)
                        Text("Last Claude notification: $lastNotif", style = MaterialTheme.typography.bodySmall)
                        Text(" ")
                        Text("Diagnostics: chat detection", fontWeight = FontWeight.Bold)
                        Text(
                            "Header text last seen in Claude (should include the open chat's title):",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            if (headers.isEmpty()) "—" else headers.joinToString("  |  "),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Last cleared by detection: ${lastCleared ?: "—"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text("Chat state: $watchState", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "Buttons seen: " + (if (buttons.isEmpty()) "—" else buttons.joinToString("  |  ")),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Chat list rows seen (⏳ = detected running):\n" +
                                (if (listRows.isEmpty()) "—" else listRows.joinToString("\n")),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(" ")
                        Text("Diagnostics: recent notifying apps", fontWeight = FontWeight.Bold)
                        Text(
                            "Package names only. Use this to confirm Claude shows up as com.anthropic.claude.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (pkgs.isEmpty()) Text("None yet.", style = MaterialTheme.typography.bodySmall)
                        pkgs.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}

private val Orange = Color(0xFFD97757)

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme())
        darkColorScheme(primary = Orange, background = Color(0xFF262624), surface = Color(0xFF262624))
    else lightColorScheme(primary = Orange, background = Color(0xFFF5F4EE), surface = Color(0xFFF5F4EE))
    MaterialTheme(colorScheme = scheme, content = content)
}
