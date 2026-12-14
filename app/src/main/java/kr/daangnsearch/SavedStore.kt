package kr.daangnsearch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** 저장된 검색 한 건의 요약 */
data class SavedMeta(
    val id: String,          // 저장 시각(밀리초) 문자열
    val keyword: String,
    val mode: String,        // "quick" | "full"
    val regionText: String,  // 예: "전국", "서울,경기"
    val savedAt: Long,
    val count: Int,
    val complete: Boolean,   // 끝까지 검색했는지
    val sig: String = "",    // 검색 조건(검색어·방식·지역 목록) 표시값: 같으면 이어서 검색 가능
    val total: Int = 0,      // 검색할 동네 수
    val doneIds: Set<Int> = emptySet(),   // 이미 검색한(또는 건너뛴) 동네 ID
    val allIds: List<Int> = emptyList(),  // 검색할 동네 ID 전체 (순서대로)
)

/**
 * 검색 결과를 앱 내부 저장소(files/searches)에 저장해요.
 *  - <id>.meta.json  : 요약 (목록 화면용, 가벼움)
 *  - <id>.items.json : 매물 목록
 * 최근 MAX_KEEP건만 남기고 오래된 것은 지워요.
 */
class SavedStore(ctx: Context) {
    companion object { const val MAX_KEEP = 30 }

    private val dir = File(ctx.filesDir, "searches").apply { mkdirs() }
    private val io = Executors.newSingleThreadExecutor()

    fun saveAsync(meta: SavedMeta, items: List<Item>, done: (() -> Unit)? = null) {
        io.execute {
            try {
                val arr = JSONArray()
                for (it in items) arr.put(toJson(it))
                writeAtomic(File(dir, "${meta.id}.items.json"), arr.toString())
                writeAtomic(File(dir, "${meta.id}.meta.json"), metaJson(meta).toString())
                prune()
            } catch (e: Exception) {
                // 저장 실패는 검색을 막지 않아요
            }
            done?.invoke()
        }
    }

    fun list(): List<SavedMeta> =
        dir.listFiles { f -> f.name.endsWith(".meta.json") }.orEmpty()
            .mapNotNull { f -> try { parseMeta(JSONObject(f.readText(Charsets.UTF_8))) } catch (e: Exception) { null } }
            .sortedByDescending { it.savedAt }

    fun load(id: String): List<Item> {
        val f = File(dir, "$id.items.json")
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText(Charsets.UTF_8))
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { fromJson(it) } }
    }

    fun delete(id: String) {
        File(dir, "$id.meta.json").delete()
        File(dir, "$id.items.json").delete()
    }

    private fun prune() {
        list().drop(MAX_KEEP).forEach { delete(it.id) }
    }

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun metaJson(m: SavedMeta) = JSONObject()
        .put("id", m.id).put("keyword", m.keyword).put("mode", m.mode)
        .put("regionText", m.regionText).put("savedAt", m.savedAt)
        .put("count", m.count).put("complete", m.complete)
        .put("sig", m.sig).put("total", m.total)
        .put("doneIds", JSONArray().apply { m.doneIds.forEach { put(it) } })
        .put("allIds", JSONArray().apply { m.allIds.forEach { put(it) } })

    private fun parseMeta(o: JSONObject) = SavedMeta(
        id = o.getString("id"), keyword = o.optString("keyword"), mode = o.optString("mode", "quick"),
        regionText = o.optString("regionText"), savedAt = o.optLong("savedAt"),
        count = o.optInt("count"), complete = o.optBoolean("complete"),
        sig = o.optString("sig"), total = o.optInt("total"),
        doneIds = o.optJSONArray("doneIds")?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() } ?: emptySet(),
        allIds = o.optJSONArray("allIds")?.let { a -> (0 until a.length()).map { a.optInt(it) } } ?: emptyList(),
    )
    private fun toJson(i: Item) = itemToJson(i)
    private fun fromJson(o: JSONObject) = itemFromJson(o)
}

fun itemToJson(i: Item): JSONObject = JSONObject()
    .put("key", i.key).put("title", i.title).put("price", i.price ?: JSONObject.NULL)
    .put("dong", i.dong).put("area", i.area).put("sido", i.sido ?: JSONObject.NULL)
    .put("status", i.status).put("instant", i.instant).put("time", i.time)
    .put("url", i.url).put("content", i.content).put("thumb", i.thumb)

fun itemFromJson(o: JSONObject) = Item(
    key = o.optString("key"),
    title = o.optString("title"),
    price = if (o.isNull("price")) null else o.optLong("price"),
    dong = o.optString("dong"),
    area = o.optString("area"),
    sido = if (o.isNull("sido")) null else o.optString("sido"),
    status = o.optString("status"),
    instant = o.optBoolean("instant"),
    time = o.optLong("time"),
    url = o.optString("url"),
    content = o.optString("content"),
    thumb = o.optString("thumb"),
)

/** 관심 목록: 하트를 누른 매물. files/favorites.json 에 저장 (최근에 추가한 것이 앞) */
class Favorites(ctx: Context) {
    private val file = File(ctx.filesDir, "favorites.json")
    private val items = LinkedHashMap<String, Item>()
    private val addedAt = HashMap<String, Long>()
    private val io = Executors.newSingleThreadExecutor()

    init {
        try {
            if (file.exists()) {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val it = itemFromJson(o)
                    items[it.key] = it
                    addedAt[it.key] = o.optLong("addedAt", 0L)
                }
            }
        } catch (e: Exception) { }
    }

    val size: Int get() = items.size
    fun contains(key: String) = items.containsKey(key)
    /** 최근 추가 순 */
    fun all(): List<Item> = items.values.sortedByDescending { addedAt[it.key] ?: 0L }

    /** 추가했으면 true, 뺐으면 false */
    fun toggle(item: Item): Boolean {
        val added = if (items.containsKey(item.key)) { items.remove(item.key); addedAt.remove(item.key); false }
        else { items[item.key] = item; addedAt[item.key] = System.currentTimeMillis(); true }
        persist()
        return added
    }

    private fun persist() {
        val arr = JSONArray()
        for (it in items.values) arr.put(itemToJson(it).put("addedAt", addedAt[it.key] ?: 0L))
        val text = arr.toString()
        io.execute {
            try {
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(text, Charsets.UTF_8)
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            } catch (e: Exception) { }
        }
    }
}
