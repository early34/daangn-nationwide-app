package kr.daangnsearch

import android.content.Context
import android.os.Handler
import android.os.Looper

/** 화면(MainActivity)이 검색 상태 변화를 받는 통로 */
interface SessionUi {
    fun onSessionItems()
    fun onSessionLog(msg: String)
    fun onSessionProgress()
    fun onSessionFinished(stopped: Boolean, finished: Boolean)
}

/**
 * 검색 상태를 화면이 아니라 앱 전체에서 들고 있어요.
 * 그래서 다른 앱으로 넘어가거나 화면이 닫혔다 다시 열려도 검색과 결과가 그대로 이어져요.
 * (실제로 앱이 꺼지지 않게 붙잡는 건 SearchService 가 해요)
 */
object SearchSession {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    lateinit var saved: SavedStore; private set

    val store = LinkedHashMap<String, Item>()
    val doneIds = HashSet<Int>()
    val progressLog = ArrayDeque<Pair<Long, Int>>()
    var search: NationwideSearch? = null
    var meta: SavedMeta? = null
    var lastAutoSave = 0L
    var startedAt = 0L
    var lastSkipped = 0
    var progDone = 0
    var progTotal = 0
    var progOffset = 0
    var etaDeadline = 0L
    var intervalMs = 3000L
    var lastLog = ""
    var blockedUntil = 0L      // 당근 막힘으로 기다리는 중이면 다시 시도할 시각
    var ui: SessionUi? = null

    val running: Boolean get() = search != null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        saved = SavedStore(app)
    }

    // ---------------------------------------------------------------- 속도 기억
    fun secPerRegion(interval: Long = intervalMs): Double {
        val overhead = app.getSharedPreferences("settings", Context.MODE_PRIVATE).getFloat("overhead2", 1.2f).toDouble()
        return interval / 1000.0 + overhead.coerceIn(0.3, 20.0)
    }

    private fun learnSpeed(elapsedSec: Double, searched: Int) {
        if (searched < 10) return
        val overhead = elapsedSec / searched - intervalMs / 1000.0
        val p = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val old = p.getFloat("overhead2", -1f)
        val v = if (old < 0) overhead else 0.6 * old + 0.4 * overhead
        p.edit().putFloat("overhead2", v.coerceIn(0.3, 20.0).toFloat()).apply()
    }

    // ---------------------------------------------------------------- 저장
    fun saveCurrent(complete: Boolean) {
        val m = meta ?: return
        lastAutoSave = System.currentTimeMillis()
        val snapshot = ArrayList(store.values)
        val next = m.copy(savedAt = lastAutoSave, count = snapshot.size, complete = complete, doneIds = HashSet(doneIds))
        meta = next
        saved.saveAsync(next, snapshot)
    }

    private val autoSaver = object : Runnable {
        override fun run() {
            if (search == null) return
            if (System.currentTimeMillis() - lastAutoSave > 20_000) saveCurrent(complete = false)
            main.postDelayed(this, 5_000)
        }
    }

    // ---------------------------------------------------------------- 검색 시작/중지
    /** regions: 이번에 실제로 검색할(남은) 동네. 결과·진행 상태는 호출 전에 준비돼 있어야 해요. */
    fun run(keyword: String, regions: List<Region>, interval: Long, smart: Boolean) {
        if (search != null) return
        intervalMs = interval
        val now = System.currentTimeMillis()
        startedAt = now
        lastAutoSave = now
        progDone = progOffset
        etaDeadline = 0L
        progressLog.clear()
        progressLog.addLast(now to progOffset)

        val s = NationwideSearch(keyword, regions, interval, smart, object : SearchListener {
            override fun onItems(items: List<Item>) = main.post {
                var added = false
                for (it in items) if (it.key.isNotEmpty() && !store.containsKey(it.key)) { store[it.key] = it; added = true }
                if (added) ui?.onSessionItems()
            }.let { }

            override fun onLog(msg: String) = main.post { lastLog = msg; ui?.onSessionLog(msg) }.let { }

            override fun onRegionDone(id: Int) = main.post { doneIds.add(id) }.let { }

            override fun onBlocked(untilMs: Long) = main.post {
                blockedUntil = untilMs
                SearchService.update(app, force = true)
                ui?.onSessionProgress()
            }.let { }

            override fun onProgress(done: Int, total: Int) = main.post {
                tick(progOffset + done, progOffset + total)
                SearchService.update(app)
                ui?.onSessionProgress()
            }.let { }

            override fun onFinished(stopped: Boolean) = main.post { finish(stopped) }.let { }
        })
        search = s
        s.start()
        main.postDelayed(autoSaver, 5_000)
        SearchService.start(app)
    }

    fun stop() {
        search?.stop()
    }

    private fun tick(done: Int, total: Int) {
        val now = System.currentTimeMillis()
        progDone = done; progTotal = total
        progressLog.addLast(now to done)
        while (progressLog.size > 21) progressLog.removeFirst()
        val left = total - done
        etaDeadline = if (left <= 0) 0L else {
            val (t0, d0) = progressLog.first()
            val rate = if (done - d0 >= 3 && now > t0) (done - d0) * 1000.0 / (now - t0) else 1.0 / secPerRegion()
            now + (left / rate * 1000).toLong()
        }
    }

    private fun finish(stopped: Boolean) {
        lastSkipped = search?.skippedCount ?: 0
        search = null
        blockedUntil = 0L
        main.removeCallbacks(autoSaver)
        val took = (System.currentTimeMillis() - startedAt) / 1000
        val finished = !stopped && doneIds.size >= progTotal
        saveCurrent(complete = finished)
        learnSpeed(took.toDouble(), progDone - progOffset - lastSkipped)
        etaDeadline = 0L
        val failed = progTotal - doneIds.size
        lastLog = (when {
            finished -> "완료"
            stopped -> "중지됨 ([이어서 검색]으로 계속할 수 있어요)"
            else -> "완료 · 실패한 ${failed}곳은 [이어서 검색]으로 다시 해요"
        }) + " · 저장됨 · " + (if (took >= 90) "${took / 60}분 ${took % 60}초" else "${took}초") +
                " · 수집 ${"%,d".format(store.size)}건" +
                (if (lastSkipped > 0) " · 겹치는 동네 ${"%,d".format(lastSkipped)}곳 건너뜀" else "")
        SearchService.finish(app, lastLog, finished)
        ui?.onSessionFinished(stopped, finished)
    }

    /** 알림에 쓸 한 줄 요약 */
    fun notificationText(): String {
        val kw = meta?.keyword ?: ""
        if (blockedUntil > System.currentTimeMillis()) {
            val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.KOREA).format(java.util.Date(blockedUntil))
            return "'$kw' 당근이 검색을 막아서 기다리는 중 · $t 에 다시 시도 · ${"%,d".format(progDone)}/${"%,d".format(progTotal)}곳"
        }
        val sec = if (etaDeadline > 0) ((etaDeadline - System.currentTimeMillis()) / 1000).coerceAtLeast(0) else -1
        val eta = when {
            sec < 0 -> ""
            sec >= 3600 -> " · 약 ${sec / 3600}시간 ${(sec % 3600) / 60}분 남음"
            sec >= 90 -> " · 약 ${(sec + 30) / 60}분 남음"
            else -> " · 곧 끝나요"
        }
        return "'$kw' ${"%,d".format(progDone)}/${"%,d".format(progTotal)}곳 · 매물 ${"%,d".format(store.size)}건$eta"
    }
}
