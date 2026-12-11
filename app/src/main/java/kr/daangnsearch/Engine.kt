package kr.daangnsearch

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

const val BASE = "https://www.daangn.com"
private const val UA = "Mozilla/5.0 (Linux; Android 14; SM-S921N) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
private const val DATA_ROUTE = "routes/_buy-sell-shell"

data class Region(val sido: String, val sgg: String, val dong: String, val id: Int)

data class Item(
    val key: String,
    val title: String,
    val price: Long?,
    val dong: String,
    val area: String,
    val sido: String?,
    val status: String,
    val instant: Boolean,
    val time: Long,          // epoch millis, 0 = 모름
    val url: String,
    val content: String,
)

object Regions {
    var quick: List<Region> = emptyList(); private set
    var full: List<Region> = emptyList(); private set
    val sidoOrder = mutableListOf<String>()
    val quickIdBySgg = HashMap<Pair<String, String>, Int>()
    val sggOrder = mutableListOf<Pair<String, String>>()

    fun load(ctx: Context) {
        if (quick.isNotEmpty()) return
        quick = read(ctx, "regions_quick.txt")
        full = read(ctx, "regions_full.txt")
        for (r in quick) {
            if (r.sido !in sidoOrder) sidoOrder.add(r.sido)
            sggOrder.add(r.sido to r.sgg)
            quickIdBySgg[r.sido to r.sgg] = r.id
        }
    }

    private fun read(ctx: Context, name: String): List<Region> =
        ctx.assets.open(name).bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() }.map {
                val p = it.trim().split("|")
                Region(p[0], p[1], p[2], p[3].toInt())
            }.toList()
        }
}

class DaangnException(msg: String) : Exception(msg)

/** 쿠키 세션 하나 = 검색 지역 하나. 작업자(스레드)마다 따로 씁니다. */
class DaangnClient {
    private val cookies = LinkedHashMap<String, String>()
    private var warmed = false

    private fun open(url: String, method: String = "GET", body: String? = null, accept: String? = null): Pair<Int, String> {
        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = method
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept", accept ?: "application/json, text/plain, */*")
                conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
                conn.setRequestProperty("Referer", "$BASE/kr/search/buy-sell/")
                synchronized(cookies) {
                    if (cookies.isNotEmpty()) {
                        conn.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                    }
                }
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                for ((k, vs) in conn.headerFields) {
                    if (k != null && k.equals("set-cookie", ignoreCase = true)) {
                        for (v in vs) {
                            val nv = v.substringBefore(";")
                            val name = nv.substringBefore("=").trim()
                            if (name.isNotEmpty()) synchronized(cookies) { cookies[name] = nv.substringAfter("=").trim() }
                        }
                    }
                }
                val stream = if (code >= 400) conn.errorStream else conn.inputStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code == 429 || code >= 500) {
                    last = DaangnException("HTTP $code")
                    Thread.sleep(2000L * (attempt + 1) + Random.nextLong(1000))
                    continue
                }
                if (code >= 400) throw DaangnException("HTTP $code")
                return code to text
            } catch (e: IOException) {
                last = e
                Thread.sleep(1500L * (attempt + 1))
            }
        }
        throw DaangnException("연결 실패: ${last?.message}")
    }

    private fun warmUp() {
        if (warmed) return
        try { open("$BASE/kr/", accept = "text/html") } catch (e: Exception) { }
        warmed = true
    }

    fun setRegion(id: Int) {
        warmUp()
        open("$BASE/kr/api/v1/regions/search-region", "POST", """{"regionId":$id}""")
    }

    fun search(keyword: String): JSONObject {
        val q = URLEncoder.encode(keyword, "UTF-8")
        val r = URLEncoder.encode(DATA_ROUTE, "UTF-8")
        val (code, text) = open("$BASE/kr/search/buy-sell/?q=$q&_data=$r")
        if (code == 204 || text.isBlank()) throw DaangnException("빈 응답 (당근 웹 구조가 바뀌었을 수 있어요)")
        return try { JSONObject(text) } catch (e: Exception) {
            throw DaangnException("JSON이 아닌 응답 (차단 또는 구조 변경 가능성)")
        }
    }
}

private val STATUS_KO = mapOf("Ongoing" to "판매중", "Reserved" to "예약중", "Closed" to "거래완료",
    "Completed" to "거래완료", "Hidden" to "숨김")

fun parseArticle(a: JSONObject, seed: Region): Item {
    val href = a.optString("href").ifEmpty { a.optString("id") }
    val url = if (href.startsWith("http")) href else BASE + href
    val instant = a.optBoolean("isInstantBuyAvailable", false)
    val price = a.optString("price").toDoubleOrNull()?.toLong()
    val ts = a.optString("boostedAt").ifEmpty { a.optString("createdAt") }
    val time = try { if (ts.isNotEmpty() && ts != "null") Instant.parse(ts).toEpochMilli() else 0L } catch (e: Exception) { 0L }
    val status = a.optString("status")
    return Item(
        key = href,
        title = a.optString("title").trim(),
        price = price,
        dong = a.optJSONObject("region")?.optString("name") ?: "",
        area = if (instant) "전국(바로구매)" else "${seed.sido} ${seed.sgg}",
        sido = if (instant) null else seed.sido,
        status = STATUS_KO[status] ?: status,
        instant = instant,
        time = time,
        url = url,
        content = a.optString("content").trim(),
    )
}

interface SearchListener {
    fun onItems(items: List<Item>)
    fun onLog(msg: String)
    fun onProgress(done: Int, total: Int)
    fun onFinished(stopped: Boolean)
}

/**
 * 시·군·구 단위로 묶어서 검색해요.
 * smart = true 이면, 같은 시·군·구 안에서 새 매물이 거의 안 나오기 시작하면
 * 나머지 동네는 이미 검색 범위에 들어간 것으로 보고 건너뛰어요.
 *  - 첫 동네의 동네 매물이 SPARSE 미만이면: 검색 반경이 시·군·구 전체를 덮으므로 바로 건너뜀
 *  - 그 외에는: 새 매물이 FEW 미만인 검색이 2번 연속 나오면 건너뜀
 */
class NationwideSearch(
    private val keyword: String,
    regions: List<Region>,
    private val workers: Int,
    private val delayMs: Long,
    private val smart: Boolean,
    private val listener: SearchListener,
) {
    companion object {
        const val SPARSE = 100
        const val FEW = 5
    }

    private val groups = ConcurrentLinkedQueue(
        regions.groupBy { it.sido to it.sgg }.map { (k, g) ->
            val q = Regions.quickIdBySgg[k]
            g.sortedBy { if (it.id == q) 0 else 1 }      // 대표 동네부터
        }
    )
    private val total = regions.size
    private val done = AtomicInteger(0)
    private val skipped = AtomicInteger(0)
    private val running = AtomicInteger(0)
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val stopped = AtomicBoolean(false)
    @Volatile private var slow = 1.0
    private val failStreak = AtomicInteger(0)

    val skippedCount: Int get() = skipped.get()

    fun start() {
        val n = workers.coerceIn(1, 6).coerceAtMost(groups.size.coerceAtLeast(1))
        running.set(n)
        repeat(n) { Thread({ work() }, "search-$it").start() }
    }

    fun stop() = stopped.set(true)

    private fun nap() {
        val d = (delayMs * slow).toLong()
        val end = System.currentTimeMillis() + d + Random.nextLong(d / 2 + 1)
        while (System.currentTimeMillis() < end && !stopped.get()) Thread.sleep(50)
    }

    private fun record(ok: Boolean) {
        if (ok) {
            failStreak.set(0)
            if (slow > 1.0) slow = maxOf(1.0, slow * 0.9)
            return
        }
        val f = failStreak.incrementAndGet()
        if (f == 5 || f == 10 || f == 20) {
            slow = minOf(8.0, slow * 2)
            listener.onLog("⚠ 연속 ${f}회 실패 → 속도를 낮춰요 (간격 ×${slow.toInt()})")
        }
        if (f >= 20) Thread.sleep(30000)
    }

    private fun work() {
        val client = DaangnClient()
        try {
            while (!stopped.get()) {
                val group = groups.poll() ?: break
                var lowStreak = 0
                for ((idx, region) in group.withIndex()) {
                    if (stopped.get()) break
                    val label = "${region.sido} ${region.sgg}(${region.dong})"
                    var skipRest = false
                    try {
                        client.setRegion(region.id)
                        val data = client.search(keyword)
                        val got = data.optJSONObject("searchRegion")?.optString("id") ?: ""
                        if (got.isNotEmpty() && got != region.id.toString()) {
                            listener.onLog("⚠ $label: 지역이 적용되지 않음 (응답 지역 $got)")
                        }
                        val arr = data.optJSONArray("buySellArticles")
                        val items = ArrayList<Item>()
                        if (arr != null) for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { items.add(parseArticle(it, region)) }
                        }
                        var local = 0
                        var fresh = 0
                        for (it in items) {
                            val isNew = seen.add(it.key)
                            if (!it.instant) { local++; if (isNew) fresh++ }
                        }
                        listener.onItems(items)
                        listener.onLog("$label: 동네 매물 ${local}건 (새 매물 ${fresh})")
                        record(true)
                        if (smart && group.size > 1) {
                            if (idx == 0 && local < SPARSE) skipRest = true
                            else if (fresh < FEW) { lowStreak++; if (lowStreak >= 2) skipRest = true }
                            else lowStreak = 0
                        }
                    } catch (e: Exception) {
                        listener.onLog("✖ $label: ${e.message}")
                        record(false)
                    }
                    listener.onProgress(done.incrementAndGet(), total)
                    if (skipRest) {
                        val rest = group.size - idx - 1
                        if (rest > 0) {
                            skipped.addAndGet(rest)
                            listener.onLog("${region.sido} ${region.sgg}: 나머지 ${rest}곳은 이미 검색 범위라 건너뜀")
                            listener.onProgress(done.addAndGet(rest), total)
                        }
                        break
                    }
                    nap()
                }
            }
        } finally {
            if (running.decrementAndGet() == 0) listener.onFinished(stopped.get())
        }
    }
}
