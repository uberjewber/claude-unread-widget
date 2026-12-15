package com.skye.claudeunread

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * One row in the widget.
 *  - Unread rows are one per chat ([id] = chat id) and collect every notification key for that chat.
 *  - Working rows ([working] = true) mirror an ongoing Claude notification; id is "w:<chat id>".
 */
data class UnreadItem(
    val id: String,
    val title: String,
    val text: String,
    val time: Long,          // latest notification
    val firstTime: Long,     // oldest unanswered notification (drives age tint)
    val count: Int = 1,
    val notifKeys: List<String> = emptyList(),
    val working: Boolean = false,
    val progress: Int = -1,  // 0..100, or -1 if unknown
)

object UnreadStore {
    private const val PREFS = "unread_store"
    private const val K_ITEMS = "items_v2"
    private const val K_PKGS = "recent_packages"
    private const val MAX_ITEMS = 50
    private const val MAX_PKGS = 12
    private const val MAX_KEYS = 20

    private val lock = Any()
    private var flow: MutableStateFlow<List<UnreadItem>>? = null
    private var pkgFlow: MutableStateFlow<List<String>>? = null

    fun items(ctx: Context): StateFlow<List<UnreadItem>> = synchronized(lock) {
        flow ?: MutableStateFlow(read(ctx)).also { flow = it }
    }

    fun recentPackages(ctx: Context): StateFlow<List<String>> = synchronized(lock) {
        pkgFlow ?: MutableStateFlow(readPkgs(ctx)).also { pkgFlow = it }
    }

    /** A normal (finished) Claude notification for [chatId]. Also ends any working row for that chat. */
    fun addUnread(ctx: Context, chatId: String, notifKey: String, title: String, text: String, time: Long) =
        synchronized(lock) {
            // A finished reply ends any working row (notification) or running row (screen-detected) for the chat.
            val cur = current(ctx).filterNot { it.id == workingId(chatId) || it.id == runningId(title) }
            val existing = cur.find { it.id == chatId }
            val item = when {
                existing == null -> UnreadItem(chatId, title, text, time, time, 1, listOf(notifKey))
                notifKey in existing.notifKeys -> // same notification updated in place
                    existing.copy(title = title, text = text, time = maxOf(time, existing.time))
                else -> existing.copy(
                    title = title, text = text, time = maxOf(time, existing.time),
                    count = existing.count + 1,
                    notifKeys = (existing.notifKeys + notifKey).takeLast(MAX_KEYS),
                )
            }
            write(ctx, cur.filterNot { it.id == chatId } + item)
        }

    /** An ongoing Claude notification (task in progress). */
    fun upsertWorking(
        ctx: Context, chatId: String, notifKey: String, title: String, text: String, time: Long, progress: Int,
    ) = synchronized(lock) {
        val id = workingId(chatId)
        val cur = current(ctx)
        val first = cur.find { it.id == id }?.firstTime ?: time
        val r = runningId(title)
        val first2 = minOf(first, cur.find { it.id == r }?.firstTime ?: first)
        val item = UnreadItem(id, title, text, time, first2, 0, listOf(notifKey), working = true, progress = progress)
        write(ctx, cur.filterNot { it.id == id || it.id == r } + item)
    }

    /** Removes the row containing [notifKey]. Returns the removed row, if any. */
    fun removeByNotifKey(ctx: Context, notifKey: String, workingOnly: Boolean): UnreadItem? = synchronized(lock) {
        val cur = current(ctx)
        val hit = cur.find { notifKey in it.notifKeys && (!workingOnly || it.working) } ?: return@synchronized null
        write(ctx, cur - hit)
        hit
    }

    fun remove(ctx: Context, id: String): UnreadItem? = synchronized(lock) {
        val cur = current(ctx)
        val hit = cur.find { it.id == id } ?: return@synchronized null
        write(ctx, cur - hit)
        hit
    }

    fun clearUnread(ctx: Context): List<UnreadItem> = synchronized(lock) {
        val (working, unread) = current(ctx).partition { it.working }
        write(ctx, working)
        unread
    }

    /** Drops notification-based working rows (rebuilt from the shade on reconnect). */
    fun clearWorking(ctx: Context) = synchronized(lock) {
        write(ctx, current(ctx).filterNot { it.id.startsWith("w:") })
    }

    /**
     * Screen-detected: [title] is still generating (left mid-reply, or marked running in Claude's chat list).
     * Skipped if the notification-based working row already covers it. Returns true if the store changed.
     */
    fun markRunning(ctx: Context, title: String, time: Long): Boolean = synchronized(lock) {
        val id = runningId(title)
        val cur = current(ctx)
        val n = normTitle(title)
        if (cur.any { it.id.startsWith("w:") && normTitle(it.title) == n }) return@synchronized false
        val existing = cur.find { it.id == id }
        if (existing != null && time - existing.time < 60_000) return@synchronized false // seen recently
        val item = UnreadItem(id, title, "Response in progress", time, existing?.firstTime ?: time, 0,
            emptyList(), working = true)
        write(ctx, cur.filterNot { it.id == id } + item)
        existing == null
    }

    /** You're looking at [title] in Claude again, so it doesn't need a running row. */
    fun clearRunning(ctx: Context, title: String): Boolean = synchronized(lock) {
        val cur = current(ctx)
        val next = cur.filterNot { it.id == runningId(title) }
        if (next.size != cur.size) { write(ctx, next); true } else false
    }

    /**
     * Running rows with no finishing notification after [maxAgeMs] are assumed done and become unread,
     * since you left mid-reply and haven't seen the result. Returns true if anything changed.
     */
    fun expireRunning(ctx: Context, maxAgeMs: Long = RUNNING_TIMEOUT_MS): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        val cur = current(ctx)
        // Based on when it was last seen running, so a long task still marked in the chat list stays.
        val stale = cur.filter { it.id.startsWith("r:") && now - it.time > maxAgeMs }
        if (stale.isEmpty()) return@synchronized false
        val converted = stale.filter { s -> cur.none { it.id == "t:${s.title}" } }.map {
            UnreadItem("t:${it.title}", it.title, "Finished while you were away", it.time + maxAgeMs,
                it.time + maxAgeMs)
        }
        write(ctx, cur - stale.toSet() + converted)
        true
    }

    fun normTitle(s: String) = s.trim().trimEnd('…', '.').lowercase()

    private fun runningId(title: String) = "r:${normTitle(title)}"

    const val RUNNING_TIMEOUT_MS = 30 * 60 * 1000L

    fun clearAll(ctx: Context) = synchronized(lock) { write(ctx, emptyList()) }

    fun notePackage(ctx: Context, pkg: String) = synchronized(lock) {
        val cur = recentPackages(ctx).value
        if (cur.firstOrNull() == pkg) return@synchronized
        val next = (listOf(pkg) + cur.filterNot { it == pkg }).take(MAX_PKGS)
        prefs(ctx).edit().putString(K_PKGS, JSONArray(next).toString()).apply()
        pkgFlow!!.value = next
    }

    private fun workingId(chatId: String) = "w:$chatId"

    private fun current(ctx: Context) = items(ctx).value

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Working rows first, then unread newest first. */
    private fun sorted(list: List<UnreadItem>) =
        list.sortedWith(compareByDescending<UnreadItem> { it.working }.thenByDescending { it.time })

    private fun write(ctx: Context, list: List<UnreadItem>) {
        val next = sorted(list).take(MAX_ITEMS)
        val arr = JSONArray()
        next.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("title", it.title).put("text", it.text)
                    .put("time", it.time).put("firstTime", it.firstTime).put("count", it.count)
                    .put("keys", JSONArray(it.notifKeys)).put("working", it.working)
                    .put("progress", it.progress)
            )
        }
        prefs(ctx).edit().putString(K_ITEMS, arr.toString()).commit()
        items(ctx)
        flow!!.value = next
    }

    private fun read(ctx: Context): List<UnreadItem> = runCatching {
        val arr = JSONArray(prefs(ctx).getString(K_ITEMS, "[]"))
        sorted((0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val keys = o.optJSONArray("keys")
            UnreadItem(
                id = o.getString("id"),
                title = o.optString("title"),
                text = o.optString("text"),
                time = o.getLong("time"),
                firstTime = o.optLong("firstTime", o.getLong("time")),
                count = o.optInt("count", 1),
                notifKeys = keys?.let { k -> (0 until k.length()).map { k.getString(it) } } ?: emptyList(),
                working = o.optBoolean("working", false),
                progress = o.optInt("progress", -1),
            )
        })
    }.getOrDefault(emptyList())

    private fun readPkgs(ctx: Context): List<String> = runCatching {
        val arr = JSONArray(prefs(ctx).getString(K_PKGS, "[]"))
        (0 until arr.length()).map { arr.getString(it) }
    }.getOrDefault(emptyList())
}
