package dev.streamshelf.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Persistent queue. All changes happen in this app process under one lock. */
object DownloadQueue {
    data class Item(val id: String, val url: String, val quality: Int, val mode: Int,
                    val sections: List<String>, val status: String = "waiting",
                    val message: String = "", val title: String = "", val outputHeight: Int = 0)
    private var cachedJson: String? = null
    private var cachedItems: List<Item> = emptyList()

    private fun read(context: Context): MutableList<Item> {
        val json = context.getSharedPreferences("download_queue", Context.MODE_PRIVATE)
            .getString("items", "[]") ?: "[]"
        if (json == cachedJson) return cachedItems.toMutableList()
        val array = JSONArray(json)
        cachedItems = (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val sections = o.optJSONArray("sections") ?: JSONArray()
            Item(o.getString("id"), o.getString("url"), o.optInt("quality"), o.optInt("mode"),
                (0 until sections.length()).map { sections.getString(it) },
                o.optString("status", "waiting"), o.optString("message"), o.optString("title"), o.optInt("outputHeight", 0).takeIf { it in listOf(0, 1080, 720, 480, 360) } ?: 0)
        }
        cachedJson = json
        return cachedItems.toMutableList()
    }

    private fun write(context: Context, items: List<Item>, cafeMigrated: Boolean = false) {
        val array = JSONArray()
        items.forEach { item -> array.put(JSONObject().put("id", item.id).put("url", item.url)
            .put("quality", item.quality).put("mode", item.mode).put("sections", JSONArray(item.sections))
            .put("status", item.status).put("message", item.message).put("title", item.title).put("outputHeight", item.outputHeight)) }
        val editor = context.getSharedPreferences("download_queue", Context.MODE_PRIVATE).edit()
            .putString("items", array.toString())
        if (cafeMigrated) editor.putBoolean("cafeMigrated", true)
        check(editor.commit()) { "대기열을 저장하지 못했습니다." }
    }

    @Synchronized fun list(context: Context): List<Item> = read(context)
    @Synchronized fun migrateCafeQueue(context: Context) {
        val prefs = context.getSharedPreferences("cafe_pocket_settings", Context.MODE_PRIVATE)
        if (context.getSharedPreferences("download_queue", Context.MODE_PRIVATE).getBoolean("cafeMigrated", false)) return
        val old = JSONArray(prefs.getString("saveQueue", "[]") ?: "[]")
        val items = read(context)
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            val state = item.optString("state")
            if (state !in listOf("대기", "진행 중", "실패")) continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            if (items.any { it.id == id }) continue
            val url = item.optString("url")
            if (!PlatformRouter.isCafe(url)) continue
            items.add(Item(id, url, 0, 0, emptyList(),
                if (state == "실패") "failed" else "waiting",
                item.optString("error"), item.optString("title")))
        }
        write(context, items, cafeMigrated = true)
    }
    @Synchronized fun add(context: Context, url: String, quality: Int, mode: Int, sections: List<String>, outputHeight: Int = 0) {
        val items = read(context)
        items.add(Item(UUID.randomUUID().toString(), url, quality, mode, sections, outputHeight = outputHeight))
        write(context, items)
    }
    @Synchronized fun recover(context: Context) {
        val items = read(context)
        if (items.none { it.status == "running" }) return
        write(context, items.map { if (it.status == "running") it.copy(status = "failed",
            message = "앱이 종료되어 중단됨 · 재시도할 수 있어요") else it })
    }
    @Synchronized fun takeNext(context: Context): Item? {
        val items = read(context)
        val item = takeNextWaiting(items) ?: return null
        write(context, items)
        return item
    }
    internal fun takeNextWaiting(items: MutableList<Item>): Item? {
        val index = items.indexOfFirst { it.status == "waiting" }
        if (index < 0) return null
        val item = items[index].copy(status = "running", message = "")
        items[index] = item
        return item
    }
    @Synchronized fun finish(context: Context, id: String, success: Boolean, message: String, title: String) {
        val items = read(context)
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return
        if (success) items.removeAt(i) else items[i] = items[i].copy(status = "failed", message = message, title = title)
        write(context, items)
    }
    @Synchronized fun defer(context: Context, id: String) {
        val items = read(context)
        val i = items.indexOfFirst { it.id == id && it.status == "running" }
        if (i >= 0) { items[i] = items[i].copy(status = "waiting"); write(context, items) }
    }
    @Synchronized fun update(context: Context, id: String, change: (Item) -> Item) {
        val items = read(context)
        val i = items.indexOfFirst { it.id == id && it.status != "running" }
        if (i >= 0) { items[i] = change(items[i]); write(context, items) }
    }
    @Synchronized fun remove(context: Context, id: String) {
        val items = read(context)
        if (items.removeAll { it.id == id && it.status != "running" }) write(context, items)
    }
    @Synchronized fun move(context: Context, id: String, direction: Int) {
        val items = read(context)
        if (moveWaiting(items, id, direction)) write(context, items)
    }
    internal fun moveWaiting(items: MutableList<Item>, id: String, direction: Int): Boolean {
        val i = items.indexOfFirst { it.id == id && it.status == "waiting" }
        if (i < 0) return false
        val j = if (direction < 0) (i - 1 downTo 0).firstOrNull { items[it].status == "waiting" }
                else (i + 1 until items.size).firstOrNull { items[it].status == "waiting" }
        if (j == null) return false
        val item = items.removeAt(i)
        items.add(j, item)
        return true
    }
}
