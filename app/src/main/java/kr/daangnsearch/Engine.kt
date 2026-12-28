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
    val thumb: String = "",   // 작은 사진 주소 (300px)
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

    /** 연결 진단: 각 단계의 결과를 사람이 읽을 수 있는 글로 돌려줘요 */
    fun diagnose(regionId: Int, keyword: String): String {
        val sb = StringBuilder()
        fun step(name: String, f: () -> String) {
            val t0 = System.currentTimeMillis()
            val r = try { f() } catch (e: Exception) { "실패: ${e.javaClass.simpleName} ${e.message}" }
            sb.append("· $name: $r (${System.currentTimeMillis() - t0}ms)\n")
        }
        step("당근 홈 접속") { val (c, t) = open("$BASE/kr/", accept = "text/html"); warmed = true; "HTTP $c, ${t.length}자" }
        step("세션 쿠키") { synchronized(cookies) { if (cookies.isEmpty()) "없음" else cookies.keys.joinToString(",") } }
        step("지역 변경") { val (c, t) = open("$BASE/kr/api/v1/regions/search-region", "POST", """{"regionId":$regionId}"""); "HTTP $c ${t.take(60)}" }
        step("검색 '$keyword'") {
            val q = URLEncoder.encode(keyword, "UTF-8")
            val r = URLEncoder.encode(DATA_ROUTE, "UTF-8")
            val (c, t) = open("$BASE/kr/search/buy-sell/?q=$q&_data=$r")
            if (t.isBlank()) "HTTP $c, 빈 응답" else try {
                val j = JSONObject(t)
                val a = j.optJSONArray("buySellArticles")
                var local = 0
                if (a != null) for (i in 0 until a.length()) if (a.optJSONObject(i)?.optBoolean("isInstantBuyAvailable") == false) local++
                "HTTP $c, 결과 ${a?.length() ?: 0}건 (동네 $local), 광고 ${j.optJSONArray("productAds")?.length() ?: 0}개, " +
                        "검색 지역 ${j.optJSONObject("searchRegion")?.optString("fullName") ?: "?"}"
            } catch (e: Exception) { "HTTP $c, JSON 아님: ${t.take(120).replace("\n", " ")}" }
        }
        return sb.toString()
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
        thumb = a.optString("thumbnail").let { t ->
            if (t.isEmpty() || t == "null") "" else t.replace(Regex("s=\\d+x\\d+"), "s=300x300")
        },
    )
}

interface SearchListener {
    fun onItems(items: List<Item>)
    fun onLog(msg: String)
    fun onProgress(done: Int, total: Int)
    fun onFinished(stopped: Boolean)
    /** 동네 하나를 끝냈거나 건너뛰었을 때 (이어서 검색용) */
    fun onRegionDone(id: Int) {}
    /** 당근이 검색을 막아서 기다리는 중: untilMs 에 다시 시도 (0 = 막힘 풀림) */
    fun onBlocked(untilMs: Long) {}
}

/**
 * 당근은 한 번에 너무 자주 지역을 바꾸면 한동안 결과를 줄여서(예: 동네 매물 1건, 전체 54건) 돌려줘요.
 * 그래서 이 엔진은
 *  - 한 번에 하나씩만 검색하고 (동시 검색 없음)
 *  - 지역을 바꿀 때마다 최소 간격(intervalMs)을 지키고
 *  - 결과가 줄어든 응답을 알아채면 잠시 기다렸다가 같은 동네를 다시 검색해요.
 * 줄어든 응답 판별: 바로구매 매물 수는 어느 지역에서 검색해도 거의 같으므로,
 *   지금까지 본 최대치의 60% 미만으로 떨어지면 제한에 걸린 것으로 봐요.
 *
 * smart = true 이면 같은 시·군·구에서 새 매물이 거의 안 나올 때 나머지 동네를 건너뛰어요(빠르지만 일부 누락).
 */
class NationwideSearch(
    private val keyword: String,
    regions: List<Region>,
    private val intervalMs: Long,
    private val smart: Boolean,
    private val listener: SearchListener,
) {
    companion object {
        const val SPARSE = 100
        const val FEW = 5
        const val COOLDOWN_MS = 25_000L
        const val PROBE = "자전거"          // 막힘 확인용: 어디서나 매물이 많은 단어
        const val MAX_RETRY = 5
    }

    private val groups = regions.groupBy { it.sido to it.sgg }.map { (k, g) ->
        val q = Regions.quickIdBySgg[k]
        g.sortedBy { if (it.id == q) 0 else 1 }      // 대표 동네부터
    }
    private val total = regions.size
    private var done = 0
    private var skipped = 0
    private val seen = HashSet<String>()
    val stopped = AtomicBoolean(false)
    @Volatile private var slow = 1.0
    private var lastSwitch = 0L
    private var maxTotal = 0
    private var goodStreak = 0
    private var failStreak = 0

    val skippedCount: Int get() = skipped

    fun start() { Thread({ work() }, "search").start() }

    fun stop() = stopped.set(true)

    private fun sleepFor(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && !stopped.get()) Thread.sleep(50)
    }

    private fun pace() {
        val gap = (intervalMs * slow).toLong() + Random.nextLong(300)
        val wait = lastSwitch + gap - System.currentTimeMillis()
        if (wait > 0) sleepFor(wait)
        lastSwitch = System.currentTimeMillis()
    }

    /** 한 동네 검색. 제한에 걸리면 기다렸다 다시 시도. 성공하면 (전체 결과, 정상 여부) */
    private fun searchRegion(client: DaangnClient, region: Region, label: String): Pair<List<Item>, Boolean>? {
        var attempt = -1
        while (attempt < MAX_RETRY) {
            attempt++
            if (stopped.get()) return null
            pace()
            try {
                client.setRegion(region.id)
                val data = client.search(keyword)
                val arr = data.optJSONArray("buySellArticles")
                val items = ArrayList<Item>()
                if (arr != null) for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { items.add(parseArticle(it, region)) }
                }
                failStreak = 0
                // 당근이 속도를 제한하면 결과를 줄여서 줘요: 광고 0개 + 결과 약 53건.
                // (정상 응답은 광고가 1개 이상이고, 보통 90~280건)
                val total = items.size
                val ads = data.optJSONArray("productAds")?.length() ?: 0
                // 결과 0건 + 광고 0개: 원래 없는 물건일 수도, 당근이 막은 것일 수도 있어요 → 흔한 단어로 확인
                if (total == 0 && ads == 0 && isBlocked(client)) {
                    if (!waitWhileBlocked(client, region)) return null
                    attempt--                     // 막힘 대기는 재시도 횟수로 세지 않아요
                    continue
                }
                val looksLimited = ads == 0 && total in 40..60
                val dropped = maxTotal >= 120 && total < maxTotal * 0.5
                val limited = looksLimited || dropped
                // 광고 없이 결과가 원래 적은 드문 검색어일 수도 있어서, 의심만 되는 경우엔 3번까지만 다시 해 봐요
                val giveUp = attempt == MAX_RETRY || (looksLimited && !dropped && attempt >= 3)
                if (!limited || giveUp) {
                    if (!limited) {
                        if (total > maxTotal) maxTotal = total
                        if (++goodStreak >= 10 && slow > 1.0) { slow = maxOf(1.0, slow * 0.85); goodStreak = 0 }
                    } else {
                        listener.onLog("⚠ $label: 제한이 풀리지 않아 받은 만큼만 저장했어요")
                    }
                    return items to !limited
                }
                goodStreak = 0
                slow = minOf(4.0, slow * 1.5)
                val wait = COOLDOWN_MS + attempt * 10_000L
                listener.onLog("⏸ 당근이 잠시 검색을 제한하고 있어요. ${wait / 1000}초 쉬었다가 $label 다시 검색해요 (${attempt + 1}번째)")
                sleepFor(wait)
            } catch (e: Exception) {
                failStreak++
                slow = minOf(4.0, slow * 1.5)
                listener.onLog("✖ $label: ${e.message}")
                if (failStreak >= 5) sleepFor(30_000)
                if (attempt >= 1) return null
            }
        }
        return null
    }

    /** 매물이 늘 많은 단어로 검색해 봐서 0건이면 '막힘'으로 봐요 */
    private fun isBlocked(client: DaangnClient): Boolean {
        return try {
            pace()
            val d = client.search(PROBE)
            (d.optJSONArray("buySellArticles")?.length() ?: 0) == 0 && (d.optJSONArray("productAds")?.length() ?: 0) == 0
        } catch (e: Exception) { false }
    }

    /**
     * 막힘이 풀릴 때까지 기다려요: 10분 → 15분 → 20분 … (최대 30분 간격), 모두 합쳐 3시간까지.
     * 풀리면 true, [중지]를 눌렀거나 3시간이 지나면 false.
     */
    private fun waitWhileBlocked(client: DaangnClient, region: Region): Boolean {
        var waitMin = 10L
        val started = System.currentTimeMillis()
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.KOREA)
        while (!stopped.get()) {
            if (System.currentTimeMillis() - started > 3 * 60 * 60 * 1000L) {
                listener.onBlocked(0)
                listener.onLog("⛔ 3시간이 지나도 당근의 막힘이 풀리지 않아 멈췄어요. 나중에 [이어서 검색]을 눌러 주세요")
                stopped.set(true)
                return false
            }
            val until = System.currentTimeMillis() + waitMin * 60_000
            listener.onBlocked(until)
            listener.onLog("⛔ 지금 당근이 이 인터넷 연결의 검색을 막고 있어요. ${fmt.format(java.util.Date(until))}에 자동으로 다시 시도해요")
            sleepFor(waitMin * 60_000)
            if (stopped.get()) break
            try {
                pace()
                client.setRegion(region.id)
                if (!isBlocked(client)) {
                    listener.onBlocked(0)
                    listener.onLog("✅ 막힘이 풀렸어요. 검색을 이어서 해요")
                    slow = maxOf(slow, 2.0)        // 풀린 직후엔 천천히
                    return true
                }
            } catch (e: Exception) { }
            waitMin = minOf(30L, waitMin + 5)
        }
        listener.onBlocked(0)
        return false
    }

    private fun work() {
        val client = DaangnClient()
        try {
            loop@ for (group in groups) {
                var lowStreak = 0
                for ((idx, region) in group.withIndex()) {
                    if (stopped.get()) break@loop
                    val label = "${region.sido} ${region.sgg}(${region.dong})"
                    val res = searchRegion(client, region, label)
                    var skipRest = false
                    if (res != null) {
                        val (items, ok) = res
                        var local = 0
                        var fresh = 0
                        for (it in items) {
                            val isNew = seen.add(it.key)
                            if (!it.instant) { local++; if (isNew) fresh++ }
                        }
                        listener.onItems(items)
                        listener.onLog("$label: 동네 매물 ${local}건 (새 매물 ${fresh})")
                        if (smart && ok && group.size > 1) {
                            if (idx == 0 && local < SPARSE) skipRest = true
                            else if (fresh < FEW) { lowStreak++; if (lowStreak >= 2) skipRest = true }
                            else lowStreak = 0
                        }
                    }
                    if (res != null) listener.onRegionDone(region.id)
                    done++
                    listener.onProgress(done, total)
                    if (skipRest) {
                        val rest = group.size - idx - 1
                        if (rest > 0) {
                            for (r in group.subList(idx + 1, group.size)) listener.onRegionDone(r.id)
                            skipped += rest
                            done += rest
                            listener.onLog("${region.sido} ${region.sgg}: 나머지 ${rest}곳은 건너뜀")
                            listener.onProgress(done, total)
                        }
                        break
                    }
                }
            }
        } finally {
            listener.onFinished(stopped.get())
        }
    }
}
