package com.skye.claudeunread

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

data class UnreadItem(
    val key: String,
    val title: String,
    val text: String,
    val time: Long,
)

/**
 * Persists outstanding Claude messages in SharedPreferences (survives reboots and
 * notification-shade clears that aren't a swipe/answer) and exposes them as a StateFlow
 * so running widget sessions and the setup screen update live.
 */
object UnreadStore {
    private const val PREFS = "unread_store"
    private const val K_ITEMS = "items"
    private const val K_PKGS = "recent_packages"
    private const val MAX_ITEMS = 50
    private const val MAX_PKGS = 12

    private val lock = Any()
    private var flow: MutableStateFlow<List<UnreadItem>>? = null
    private var pkgFlow: MutableStateFlow<List<String>>? = null

    fun items(ctx: Context): StateFlow<List<UnreadItem>> = synchronized(lock) {
        flow ?: MutableStateFlow(read(ctx)).also { flow = it }
    }

    fun recentPackages(ctx: Context): StateFlow<List<String>> = synchronized(lock) {
        pkgFlow ?: MutableStateFlow(readPkgs(ctx)).also { pkgFlow = it }
    }

    fun upsert(ctx: Context, item: UnreadItem) = synchronized(lock) {
        val list = (current(ctx).filterNot { it.key == item.key } + item)
            .sortedByDescending { it.time }
            .take(MAX_ITEMS)
        write(ctx, list)
    }

    fun remove(ctx: Context, key: String): Boolean = synchronized(lock) {
        val cur = current(ctx)
        val next = cur.filterNot { it.key == key }
        if (next.size != cur.size) { write(ctx, next); true } else false
    }

    fun clear(ctx: Context) = synchronized(lock) { write(ctx, emptyList()) }

    fun notePackage(ctx: Context, pkg: String) = synchronized(lock) {
        val cur = recentPackages(ctx).value
        if (cur.firstOrNull() == pkg) return@synchronized
        val next = (listOf(pkg) + cur.filterNot { it == pkg }).take(MAX_PKGS)
        prefs(ctx).edit().putString(K_PKGS, JSONArray(next).toString()).apply()
        pkgFlow!!.value = next
    }

    private fun current(ctx: Context) = items(ctx).value

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun write(ctx: Context, list: List<UnreadItem>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("key", it.key).put("title", it.title)
                    .put("text", it.text).put("time", it.time)
            )
        }
        prefs(ctx).edit().putString(K_ITEMS, arr.toString()).commit()
        items(ctx)
        flow!!.value = list
    }

    private fun read(ctx: Context): List<UnreadItem> = runCatching {
        val arr = JSONArray(prefs(ctx).getString(K_ITEMS, "[]"))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            UnreadItem(o.getString("key"), o.optString("title"), o.optString("text"), o.getLong("time"))
        }.sortedByDescending { it.time }
    }.getOrDefault(emptyList())

    private fun readPkgs(ctx: Context): List<String> = runCatching {
        val arr = JSONArray(prefs(ctx).getString(K_PKGS, "[]"))
        (0 until arr.length()).map { arr.getString(it) }
    }.getOrDefault(emptyList())
}
