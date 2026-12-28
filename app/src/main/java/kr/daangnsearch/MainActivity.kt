package kr.daangnsearch

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), SessionUi {

    private lateinit var etKeyword: EditText
    private lateinit var btnSearch: Button
    private lateinit var rbFull: RadioButton
    private lateinit var tvSido: TextView
    private lateinit var tvGu: TextView
    private lateinit var btnSort: Button
    private lateinit var tvEstimate: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var pbar: ProgressBar
    private val adapter = ResultAdapter()

    private val main = Handler(Looper.getMainLooper())
    // 검색 상태는 SearchSession(앱 전체)이 들고 있어요. 화면이 다시 만들어져도 그대로 이어져요.
    private val store get() = SearchSession.store
    private var search: NationwideSearch?
        get() = SearchSession.search
        set(v) { SearchSession.search = v }
    private lateinit var saved: SavedStore
    private lateinit var favs: Favorites
    private lateinit var panelSearch: View
    private lateinit var tvFavHeader: TextView
    private var showingFavs = false
    private var currentMeta: SavedMeta?
        get() = SearchSession.meta
        set(v) { SearchSession.meta = v }



    private var etaText = ""
    private var baseStatus = ""
    // 남은 시간 계산: 최근 진행 기록 (시각, 완료 수)

    private val progDone get() = SearchSession.progDone
    private val progTotal get() = SearchSession.progTotal
    private val etaDeadline get() = SearchSession.etaDeadline
    // 이어서 검색
    private val doneIds get() = SearchSession.doneIds

    private var resumable: SavedMeta? = null   // 이어서 검색할 수 있는 멈춘 검색
    private lateinit var btnResume: Button
    private var dirty = false

    // 지역 선택 (비어 있으면 전부)
    // 지역 선택 (여러 개 가능)
    //  selSidos 비어 있음 = 전국
    //  고른 시/도마다: 그 시/도의 구/군을 하나라도 골랐으면 그 구/군만, 아니면 시/도 전체
    private val selSidos = LinkedHashSet<String>()
    private val selGus = LinkedHashSet<Pair<String, String>>()

    // 필터/설정
    private var minPrice: Long? = null
    private var maxPrice: Long? = null
    private var onSaleOnly = true
    private var includeInstant = true
    private var titleOnly = true      // 검색어가 제목에 있는 것만 보기 (기본 켜짐)
    private var hiddenByTitle = 0
    private var exclude = ""
    private var intervalMs = 4000L   // 지역 전환 최소 간격
    private var smart = false
    private var sortMode = 0      // 0 최신순, 1 낮은 가격순, 2 높은 가격순

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Regions.load(this)
        SearchSession.init(this)
        saved = SearchSession.saved
        favs = Favorites(this)
        loadRegionSel()
        loadPrefs()

        etKeyword = findViewById(R.id.etKeyword)
        btnSearch = findViewById(R.id.btnSearch)
        rbFull = findViewById(R.id.rbFull)
        tvSido = findViewById(R.id.tvSido)
        tvGu = findViewById(R.id.tvGu)
        try {
            val v = packageManager.getPackageInfo(packageName, 0).versionName
            findViewById<TextView>(R.id.tvSubtitle).text = "전국에서 원하는 물건을 찾아보세요 (v$v)"
        } catch (e: Exception) { }
        btnSort = findViewById(R.id.btnSort)
        tvEstimate = findViewById(R.id.tvEstimate)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        pbar = findViewById(R.id.pbar)

        val rv = findViewById<RecyclerView>(R.id.rvResults)
        rv.layoutManager = LinearLayoutManager(this)
        rv.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))
        rv.adapter = adapter
        adapter.onClick = { openUrl(it.url) }
        adapter.onLongClick = { showDetail(it) }
        adapter.isFav = { favs.contains(it.key) }
        adapter.onHeart = { item ->
            val added = favs.toggle(item)
            toast(if (added) "관심 목록에 저장했어요" else "관심 목록에서 뺐어요")
            updateFavButton()
            refresh()
        }

        btnSearch.setOnClickListener { if (search == null) startSearch() else stopSearch() }
        btnResume = findViewById(R.id.btnResume)
        btnResume.setOnClickListener { resumeSearch() }
        Thread {
            val last = saved.list().firstOrNull()
            main.post { if (search == null && last != null && !last.complete) { resumable = last; updateResumeButton() } }
        }.start()
        etKeyword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { if (search == null) startSearch(); true } else false
        }
        findViewById<RadioButton>(R.id.rbQuick).setOnCheckedChangeListener { _, _ -> updateEstimate() }
        rbFull.setOnCheckedChangeListener { _, _ -> updateEstimate() }
        findViewById<View>(R.id.boxSido).setOnClickListener { pickSido() }
        findViewById<View>(R.id.boxGu).setOnClickListener { pickGu() }
        findViewById<Button>(R.id.btnFilter).setOnClickListener { showFilterDialog() }
        btnSort.setOnClickListener {
            sortMode = (sortMode + 1) % 3
            btnSort.text = arrayOf("최신순", "낮은 가격순", "높은 가격순")[sortMode]
            refresh()
        }
        findViewById<Button>(R.id.btnSaved).setOnClickListener { showSavedDialog() }
        findViewById<CheckBox>(R.id.cbExact).apply {
            isChecked = titleOnly
            setOnCheckedChangeListener { _, b -> titleOnly = b; savePrefs(); refresh() }
        }
        panelSearch = findViewById(R.id.panelSearch)
        tvFavHeader = findViewById(R.id.tvFavHeader)
        findViewById<View>(R.id.tabSearch).setOnClickListener { if (showingFavs) { showingFavs = false; updateFavButton(); refresh() } }
        findViewById<View>(R.id.tabFav).setOnClickListener {
            if (!showingFavs) {
                showingFavs = true
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(etKeyword.windowToken, 0)
                updateFavButton(); refresh()
            }
        }
        updateFavButton()

        tvStatus.text = "검색어를 입력하고 [검색]을 누르세요. 결과를 누르면 당근 페이지가 열리고, 길게 누르면 내용을 볼 수 있어요."
        updateRegionButton()
        updateEstimate()
    }

    override fun onDestroy() {
        // 검색은 멈추지 않아요 (SearchService 가 백그라운드에서 이어가요). 화면 연결만 끊어요.
        if (SearchSession.ui === this) SearchSession.ui = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        SearchSession.ui = this
        if (search != null) {
            // 백그라운드에서 진행된 내용을 화면에 반영
            btnSearch.text = "중지"
            pbar.max = progTotal.coerceAtLeast(1)
            pbar.progress = progDone
            if (SearchSession.lastLog.isNotEmpty()) tvLog.text = SearchSession.lastLog
            refresh()
            main.removeCallbacks(ticker); main.post(ticker)
        } else if (btnSearch.text == "중지") {
            // 화면이 없는 동안 검색이 끝났어요
            onSessionFinished(stopped = false, finished = currentMeta?.complete == true)
        }
    }

    // ------------------------------------------------------------------ SearchSession 알림 받기
    override fun onSessionItems() { dirty = true }
    override fun onSessionLog(msg: String) { tvLog.text = msg }
    override fun onSessionProgress() { pbar.progress = progDone; updateEtaText() }
    override fun onSessionFinished(stopped: Boolean, finished: Boolean) {
        etaText = ""
        btnSearch.text = "검색"
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        resumable = if (finished) null else currentMeta
        updateResumeButton()
        updateEstimate()
        tvLog.text = SearchSession.lastLog
        refresh()
    }

    // ------------------------------------------------------------------ 검색
    private fun selectedRegions(): List<Region> {
        val pool = if (rbFull.isChecked) Regions.full else Regions.quick
        if (selSidos.isEmpty()) return pool
        val guSidos = selGus.map { it.first }.toSet()
        return pool.filter { r ->
            r.sido in selSidos && (r.sido !in guSidos || (r.sido to r.sgg) in selGus)
        }
    }

    /** 검색 조건 표시값: 검색어·방식·검색할 동네 목록이 같으면 같은 값 */
    private fun searchSig(kw: String, regions: List<Region>): String {
        val mode = if (rbFull.isChecked) "full" else "quick"
        val ids = regions.joinToString(",") { it.id.toString() }
        return "$mode|${kw.lowercase()}|${regions.size}|${ids.hashCode()}"
    }

    /** [검색]: 언제나 처음부터 새로 검색 */
    private fun startSearch() {
        val kw = etKeyword.text.toString().trim()
        if (kw.isEmpty()) { toast("검색어를 입력해 주세요."); return }
        val regions = selectedRegions()
        if (regions.isEmpty()) { toast("검색할 지역을 골라 주세요."); return }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(etKeyword.windowToken, 0)
        beginSearch(kw, regions, searchSig(kw, regions), null, emptyList())
    }

    /** [이어서 검색]: 멈춘 검색의 남은 동네만 검색 */
    private fun resumeSearch() {
        val meta = resumable ?: return
        if (search != null) return
        val pool = (if (meta.mode == "full") Regions.full else Regions.quick).associateBy { it.id }
        val regions = meta.allIds.mapNotNull { pool[it] }
        if (regions.isEmpty()) { toast("이어서 검색할 정보가 없어요."); resumable = null; updateResumeButton(); return }
        btnResume.isEnabled = false
        Thread {
            val items = try { saved.load(meta.id) } catch (e: Exception) { emptyList() }
            main.post {
                btnResume.isEnabled = true
                etKeyword.setText(meta.keyword)
                if (meta.mode == "full") rbFull.isChecked = true else findViewById<RadioButton>(R.id.rbQuick).isChecked = true
                beginSearch(meta.keyword, regions, meta.sig, meta, items)
            }
        }.start()
    }

    private fun updateResumeButton() {
        val m = resumable
        val ok = search == null && m != null && !m.complete && m.allIds.isNotEmpty() && m.doneIds.size < m.allIds.size
        btnResume.visibility = if (ok) View.VISIBLE else View.GONE
        if (ok && m != null) btnResume.text = "이어서 검색 (${"%,d".format(m.allIds.size - m.doneIds.size)}곳)"
    }

    private fun beginSearch(kw: String, allRegions: List<Region>, sig: String, resume: SavedMeta?, resumeItems: List<Item>) {
        if (search != null) return
        store.clear()
        doneIds.clear()
        etaText = ""
        if (showingFavs) { showingFavs = false; updateFavButton() }
        val now = System.currentTimeMillis()
        val regions: List<Region>
        if (resume != null) {
            for (it in resumeItems) store[it.key] = it
            doneIds.addAll(resume.doneIds)
            regions = allRegions.filter { it.id !in doneIds }
            currentMeta = resume.copy(total = allRegions.size,
                allIds = resume.allIds.ifEmpty { allRegions.map { it.id } })
        } else {
            regions = allRegions
            currentMeta = SavedMeta(now.toString(), kw, if (rbFull.isChecked) "full" else "quick",
                regionLabel(), now, 0, false, sig, allRegions.size, emptySet(), allRegions.map { it.id })
        }
        SearchSession.progOffset = allRegions.size - regions.size
        SearchSession.progTotal = allRegions.size
        refresh()
        if (regions.isEmpty()) {          // 남은 동네가 없으면 바로 완료 처리
            saveCurrent(complete = true)
            resumable = null; updateResumeButton()
            tvLog.text = "이미 모든 동네를 검색했어요 · 수집 ${"%,d".format(store.size)}건"
            return
        }
        askNotificationPermission()
        pbar.max = allRegions.size
        pbar.progress = SearchSession.progOffset
        btnSearch.text = "중지"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvLog.text = if (resume != null)
            "'$kw' 이어서 검색: 남은 ${"%,d".format(regions.size)}곳 (전체 ${"%,d".format(allRegions.size)}곳)"
        else "'$kw' 검색 시작: ${"%,d".format(regions.size)}개 지역"
        SearchSession.lastLog = tvLog.text.toString()
        SearchSession.ui = this
        SearchSession.run(kw, regions, intervalMs, smart && rbFull.isChecked)
        resumable = null
        updateResumeButton()
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    /** 안드로이드 13 이상: 진행 알림을 보여 주려면 알림 권한이 필요해요 (거절해도 검색은 돼요) */
    private fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val p = getSharedPreferences("settings", MODE_PRIVATE)
            if (!p.getBoolean("askedNotif", false)) {
                p.edit().putBoolean("askedNotif", true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (dirty) { dirty = false; refresh() } else if (search != null) updateEtaText()
            if (search != null) main.postDelayed(this, 600)
        }
    }

    private fun stopSearch() {
        SearchSession.stop()
        tvLog.text = "중지 요청… 진행 중인 지역까지만 마치고 멈춰요."
    }

    // ------------------------------------------------------------------ 목록
    private fun filtered(): List<Item> {
        val tokens = TextMatch.tokens(currentMeta?.keyword ?: etKeyword.text.toString())
        val ex = exclude.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        var hidden = 0
        val out = store.values.filter { it ->
            if (it.instant && !includeInstant) return@filter false
            if (onSaleOnly && it.status != "판매중" && it.status.isNotEmpty()) return@filter false
            val p = it.price
            if (minPrice != null && (p == null || p < minPrice!!)) return@filter false
            if (maxPrice != null && (p == null || p > maxPrice!!)) return@filter false
            val t = it.title.lowercase()
            if (ex.any { w -> t.contains(w) }) return@filter false
            if (titleOnly && !TextMatch.titleHasAll(it.title, tokens)) { hidden++; return@filter false }
            true
        }
        hiddenByTitle = hidden
        return when (sortMode) {
            1 -> out.sortedBy { it.price ?: Long.MAX_VALUE }
            2 -> out.sortedByDescending { it.price ?: -1L }
            else -> out.sortedByDescending { it.time }
        }
    }

    /** 아래 탭(검색 / 저장) 상태를 화면에 반영 */
    private fun updateFavButton() {
        val on = 0xFFFF6F0F.toInt(); val off = 0xFFAAAAAA.toInt()
        panelSearch.visibility = if (showingFavs) View.GONE else View.VISIBLE
        tvFavHeader.visibility = if (showingFavs) View.VISIBLE else View.GONE
        tvFavHeader.text = "관심 목록 · ${"%,d".format(favs.size)}건"
        findViewById<android.widget.ImageView>(R.id.icTabSearch).setColorFilter(if (showingFavs) off else on)
        findViewById<android.widget.ImageView>(R.id.icTabFav).setColorFilter(if (showingFavs) on else off)
        findViewById<TextView>(R.id.tvTabSearch).setTextColor(if (showingFavs) off else on)
        findViewById<TextView>(R.id.tvTabFav).setTextColor(if (showingFavs) on else off)
    }

    private fun refresh() {
        if (showingFavs) {
            val list = favs.all().let { l ->
                when (sortMode) {
                    1 -> l.sortedBy { it.price ?: Long.MAX_VALUE }
                    2 -> l.sortedByDescending { it.price ?: -1L }
                    else -> l     // 최근에 저장한 순
                }
            }
            adapter.submit(list)
            tvFavHeader.text = if (list.isEmpty()) "관심 목록이 비어 있어요\n검색 결과에서 ♡를 누르면 여기에 모여요"
                else "관심 목록 · ${"%,d".format(list.size)}건"
            return
        }
        val items = filtered()
        adapter.submit(items)
        val local = items.count { !it.instant }
        baseStatus = "표시 ${"%,d".format(items.size)}건 (직거래 ${"%,d".format(local)} · 바로구매 " +
                "${"%,d".format(items.size - local)}) / 수집 ${"%,d".format(store.size)}건" +
                (if (hiddenByTitle > 0) " · 검색어와 다른 ${"%,d".format(hiddenByTitle)}건 숨김" else "")
        if (search != null) updateEtaText() else tvStatus.text = baseStatus + etaText
    }

    // ------------------------------------------------------------------ 지역 선택
    private fun regionLabel(): String {
        if (selSidos.isEmpty()) return "전국"
        val guSidos = selGus.map { it.first }.toSet()
        return selSidos.joinToString(", ") { sd ->
            if (sd in guSidos) sd + " " + selGus.filter { it.first == sd }.joinToString("·") { it.second } else "$sd 전체"
        }
    }

    private fun moreText(list: List<String>, empty: String) = when (list.size) {
        0 -> empty
        1 -> list[0]
        else -> "${list[0]} 외 ${list.size - 1}"
    }

    private fun updateRegionButton() {
        tvSido.text = moreText(selSidos.toList(), "전국")
        tvGu.text = moreText(selGus.map { it.second }, "전체")
        tvGu.setTextColor(if (selSidos.isEmpty()) 0xFFAAAAAA.toInt() else 0xFF222222.toInt())
    }

    private fun loadRegionSel() {
        val p = getSharedPreferences("settings", MODE_PRIVATE)
        selSidos.clear(); selGus.clear()
        p.getString("sidos", "")!!.split("\n").filter { it in Regions.sidoOrder }.forEach { selSidos.add(it) }
        val want = p.getString("gus", "")!!.split("\n").toSet()
        Regions.sggOrder.filter { it.first in selSidos && "${it.first}|${it.second}" in want }.forEach { selGus.add(it) }
    }

    private fun saveRegionSel() {
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putString("sidos", selSidos.joinToString("\n"))
            .putString("gus", selGus.joinToString("\n") { "${it.first}|${it.second}" }).apply()
    }

    private fun regionChanged() {
        saveRegionSel(); updateRegionButton(); updateEstimate()
    }

    private fun pickSido() {
        val names = Regions.sidoOrder
        val labels: Array<CharSequence> = names.map { it as CharSequence }.toTypedArray()
        val checked = BooleanArray(names.size) { names[it] in selSidos }
        AlertDialog.Builder(this)
            .setTitle("시/도 (여러 개 선택 가능)")
            .setMultiChoiceItems(labels, checked) { _, i, b -> checked[i] = b }
            .setPositiveButton("확인") { _, _ ->
                selSidos.clear()
                names.forEachIndexed { i, n -> if (checked[i]) selSidos.add(n) }
                selGus.retainAll { it.first in selSidos }
                regionChanged()
            }
            .setNeutralButton("전국") { _, _ -> selSidos.clear(); selGus.clear(); regionChanged() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun pickGu() {
        if (selSidos.isEmpty()) { toast("시/도를 먼저 골라 주세요."); pickSido(); return }
        val list = Regions.sggOrder.filter { it.first in selSidos }
        val multi = selSidos.size > 1
        val labels: Array<CharSequence> = list.map { (if (multi) "${it.first} ${it.second}" else it.second) as CharSequence }.toTypedArray()
        val checked = BooleanArray(list.size) { list[it] in selGus }
        AlertDialog.Builder(this)
            .setTitle("구/군 (안 고른 시/도는 전체)")
            .setMultiChoiceItems(labels, checked) { _, i, b -> checked[i] = b }
            .setPositiveButton("확인") { _, _ ->
                selGus.clear()
                list.forEachIndexed { i, p -> if (checked[i]) selGus.add(p) }
                regionChanged()
            }
            .setNeutralButton("전체") { _, _ -> selGus.clear(); regionChanged() }
            .setNegativeButton("취소", null)
            .show()
    }

    // ------------------------------------------------------------------ 남은 시간
    private fun secPerRegion(): Double = SearchSession.secPerRegion(intervalMs)

    /** 1초마다 줄어드는 남은 시간 표시 */
    private fun updateEtaText() {
        val prog = " · 진행 ${"%,d".format(progDone)}/${"%,d".format(progTotal)}"
        val bu = SearchSession.blockedUntil
        etaText = if (bu > System.currentTimeMillis()) {
            val left = (bu - System.currentTimeMillis()) / 1000
            prog + " · ⛔ 당근 막힘으로 대기 중 (${left / 60}분 ${left % 60}초 뒤 다시 시도)"
        } else if (etaDeadline == 0L) prog else {
            val sec = ((etaDeadline - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            prog + " · 남은 시간 " + when {
                sec >= 3600 -> "약 ${sec / 3600}시간 ${(sec % 3600) / 60}분"
                sec >= 90 -> "약 ${(sec + 30) / 60}분"
                sec > 5 -> "약 ${sec}초"
                else -> "곧 끝나요"
            }
        }
        tvStatus.text = baseStatus + etaText
    }

    private fun updateEstimate() {
        val n = selectedRegions().size
        val per = secPerRegion()
        fun fmt(x: Double) = when {
            x >= 3600 -> "${(x / 3600).toInt()}시간 ${((x % 3600) / 60).toInt()}분"
            x >= 90 -> "${((x + 30) / 60).toInt()}분"
            else -> "${x.toInt()}초"
        }
        var t = "${"%,d".format(n)}곳 검색 · 예상 "
        t += if (rbFull.isChecked && smart) {
            val groups = selectedRegions().map { it.sido to it.sgg }.toSet().size
            "${fmt(groups * per)}~${fmt(n * per)}"
        } else fmt(n * per)
        if (n * per > 1800) t += " · 지역을 줄이면 빨라져요"
        tvEstimate.text = t
    }

    // ------------------------------------------------------------------ 필터
    private fun showFilterDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        fun num(hint: String, v: String) = EditText(this).apply {
            this.hint = hint; inputType = InputType.TYPE_CLASS_NUMBER; setText(v)
        }
        val etMin = num("최저 가격 (원)", minPrice?.toString() ?: "")
        val etMax = num("최고 가격 (원)", maxPrice?.toString() ?: "")
        val cbSale = CheckBox(this).apply { text = "판매중만"; isChecked = onSaleOnly }
        val cbInstant = CheckBox(this).apply { text = "바로구매(전국 택배) 포함"; isChecked = includeInstant }
        val etEx = EditText(this).apply { hint = "제외어 (쉼표로 구분, 예: 케이스,충전기)"; setText(exclude) }
        val tvAdv = TextView(this).apply { text = "\n고급 설정"; textSize = 13f }
        val cbSmart = CheckBox(this).apply { text = "전체 동네: 겹치는 동네 건너뛰기 (빠르지만 일부 누락)"; isChecked = smart }
        val tvDelay = TextView(this).apply { text = "지역 전환 간격 (초, 2 이상 · 기본 4)"; textSize = 12f }
        val etDelay = EditText(this).apply {
            hint = "3"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText((intervalMs / 1000.0).toString())
        }
        val btnBattery = Button(this).apply {
            text = "배터리 최적화 끄기 (백그라운드 검색이 멈출 때)"
            textSize = 13f
            setOnClickListener {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    toast("목록에서 '당근레이더'를 찾아 '최적화 안 함' 또는 '제한 없음'으로 바꿔 주세요.")
                } catch (e: Exception) {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")))
                }
            }
        }
val btnDiag = Button(this).apply {
            text = "연결 진단 (검색이 안 될 때)"
            textSize = 13f
            setOnClickListener { runDiagnosis() }
        }
        listOf(etMin, etMax, cbSale, cbInstant, etEx, tvAdv, cbSmart, tvDelay, etDelay, btnBattery, btnDiag).forEach { box.addView(it) }
        val scroll = android.widget.ScrollView(this).apply { addView(box) }

        AlertDialog.Builder(this)
            .setTitle("필터")
            .setView(scroll)
            .setPositiveButton("적용") { _, _ ->
                minPrice = etMin.text.toString().replace(",", "").toLongOrNull()
                maxPrice = etMax.text.toString().replace(",", "").toLongOrNull()
                onSaleOnly = cbSale.isChecked
                includeInstant = cbInstant.isChecked
                exclude = etEx.text.toString()
                intervalMs = ((etDelay.text.toString().toDoubleOrNull() ?: 4.0).coerceIn(2.0, 30.0) * 1000).toLong()
                smart = cbSmart.isChecked
                savePrefs(); updateEstimate(); refresh()
            }
            .setNeutralButton("초기화") { _, _ ->
                minPrice = null; maxPrice = null; onSaleOnly = true; includeInstant = true
                exclude = ""; intervalMs = 4000; smart = false
                savePrefs(); updateEstimate(); refresh()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("settings", MODE_PRIVATE)
        onSaleOnly = p.getBoolean("onSale", true)
        includeInstant = p.getBoolean("instant", true)
        titleOnly = p.getBoolean("titleOnly3", true)
        exclude = p.getString("exclude", "") ?: ""
        intervalMs = p.getLong("interval4", 4000)
        smart = p.getBoolean("smart3", false)
    }

    private fun savePrefs() {
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putBoolean("onSale", onSaleOnly).putBoolean("instant", includeInstant)
            .putBoolean("titleOnly3", titleOnly).putString("exclude", exclude)
            .putLong("interval4", intervalMs).putBoolean("smart3", smart).apply()
    }

    // ------------------------------------------------------------------ 저장
    private fun saveCurrent(complete: Boolean) = SearchSession.saveCurrent(complete)

    private fun showSaved(meta: SavedMeta, items: List<Item>) {
        if (showingFavs) { showingFavs = false; updateFavButton() }
        doneIds.clear(); doneIds.addAll(meta.doneIds)
        resumable = if (!meta.complete) meta else null
        updateResumeButton()
        store.clear()
        for (it in items) store[it.key] = it
        currentMeta = meta
        etKeyword.setText(meta.keyword)
        pbar.progress = 0
        etaText = ""
        refresh()
        val fmt = SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA)
        tvLog.text = "저장된 결과 · ${fmt.format(Date(meta.savedAt))} · ${meta.regionText}" +
                (if (meta.mode == "full") " 전체 동네" else " 빠른 검색") + (if (meta.complete) "" else " (중간에 멈춤)")
    }

    private fun showSavedDialog() {
        if (search != null) { toast("검색 중에는 열 수 없어요. 먼저 중지해 주세요."); return }
        Thread {
            val list = saved.list()
            main.post {
                if (list.isEmpty()) { toast("저장된 검색 결과가 없어요."); return@post }
                val fmt = SimpleDateFormat("M/d HH:mm", Locale.KOREA)
                val labels: Array<CharSequence> = list.map {
                    ("${it.keyword}  ·  ${fmt.format(Date(it.savedAt))}  ·  ${"%,d".format(it.count)}건\n" +
                            "${it.regionText} ${if (it.mode == "full") "전체 동네" else "빠른 검색"}" +
                            (if (it.complete) "" else " · 중간에 멈춤")) as CharSequence
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("저장된 검색 (최근 ${SavedStore.MAX_KEEP}건)")
                    .setItems(labels) { _, i -> savedActions(list[i]) }
                    .setNegativeButton("닫기", null)
                    .show()
            }
        }.start()
    }

    private fun savedActions(meta: SavedMeta) {
        AlertDialog.Builder(this)
            .setTitle(meta.keyword)
            .setItems(arrayOf<CharSequence>("열기", "삭제")) { _, which ->
                if (which == 0) {
                    Thread {
                        val items = try { saved.load(meta.id) } catch (e: Exception) { emptyList() }
                        main.post { showSaved(meta, items) }
                    }.start()
                } else {
                    AlertDialog.Builder(this)
                        .setMessage("'${meta.keyword}' 검색 결과를 삭제할까요? 되돌릴 수 없어요.")
                        .setPositiveButton("삭제") { _, _ ->
                            Thread { saved.delete(meta.id); main.post { toast("삭제했어요.") } }.start()
                        }
                        .setNegativeButton("취소", null)
                        .show()
                }
            }
            .show()
    }

    // ------------------------------------------------------------------ 기타
    private fun openUrl(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast("열 수 있는 앱이 없어요.") }
    }

    private fun showDetail(it: Item) {
        AlertDialog.Builder(this)
            .setTitle(it.title)
            .setMessage("${priceText(it.price)} · ${it.dong} · ${it.status}\n${it.area}\n\n${it.content}")
            .setPositiveButton("당근에서 열기") { _, _ -> openUrl(it.url) }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** 당근과 주고받는 과정을 단계별로 확인해서 보여 줘요 (캡처해서 보내 주시면 원인을 찾을 수 있어요) */
    private fun runDiagnosis() {
        if (search != null) { toast("검색 중에는 진단할 수 없어요. 먼저 중지해 주세요."); return }
        val kw = etKeyword.text.toString().trim().ifEmpty { "자전거" }
        val region = selectedRegions().firstOrNull() ?: Regions.quick.first()
        val dlg = AlertDialog.Builder(this).setTitle("연결 진단 중…").setMessage("잠시만 기다려 주세요 (최대 1분)").setCancelable(false).show()
        Thread {
            val report = try { DaangnClient().diagnose(region.id, kw) } catch (e: Exception) { "진단 실패: ${e.message}" }
            val v = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
            val net = try {
                val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                when {
                    caps == null -> "연결 없음"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "와이파이"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "모바일 데이터"
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "기타"
                }
            } catch (e: Exception) { "?" }
            val text = "앱 v$v · 안드로이드 ${android.os.Build.VERSION.RELEASE} · $net\n" +
                    "테스트 지역: ${region.sido} ${region.sgg} ${region.dong}\n\n$report\n" +
                    "마지막 검색 메시지: ${SearchSession.lastLog.ifEmpty { "없음" }}"
            main.post {
                dlg.dismiss()
                AlertDialog.Builder(this).setTitle("연결 진단 결과").setMessage(text)
                    .setPositiveButton("복사") { _, _ ->
                        val cb = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cb.setPrimaryClip(android.content.ClipData.newPlainText("진단", text))
                        toast("복사했어요. 채팅에 붙여 넣어 주세요.")
                    }
                    .setNegativeButton("닫기", null).show()
            }
        }.start()
    }
}

fun priceText(p: Long?): String = when (p) {
    null -> "-"
    0L -> "나눔"
    else -> "%,d원".format(p)
}

fun agoText(t: Long): String {
    if (t <= 0) return ""
    val sec = (System.currentTimeMillis() - t) / 1000
    return when {
        sec < 60 -> "방금"
        sec < 3600 -> "${sec / 60}분 전"
        sec < 86400 -> "${sec / 3600}시간 전"
        sec < 86400L * 30 -> "${sec / 86400}일 전"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date(t))
    }
}

class ResultAdapter : RecyclerView.Adapter<ResultAdapter.VH>() {
    private var items: List<Item> = emptyList()
    var onClick: (Item) -> Unit = {}
    var onLongClick: (Item) -> Unit = {}
    var isFav: (Item) -> Boolean = { false }
    var onHeart: (Item) -> Unit = {}

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: android.widget.ImageView = v.findViewById(R.id.ivThumb)
        val heart: android.widget.ImageView = v.findViewById(R.id.ivHeart)
        val title: TextView = v.findViewById(R.id.tvTitle)
        val price: TextView = v.findViewById(R.id.tvPrice)
        val badge: TextView = v.findViewById(R.id.tvBadge)
        val meta: TextView = v.findViewById(R.id.tvMeta)
    }

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<Item>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_result, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        val it = items[pos]
        h.title.text = it.title
        h.price.text = priceText(it.price)
        h.badge.visibility = if (it.instant) View.VISIBLE else View.GONE
        val parts = mutableListOf(it.dong)
        if (!it.instant) parts.add(it.area)
        agoText(it.time).takeIf { s -> s.isNotEmpty() }?.let { s -> parts.add(s) }
        if (it.status != "판매중") parts.add(it.status)
        h.meta.text = parts.filter { s -> s.isNotEmpty() }.joinToString(" · ")

        val radius = (10 * h.itemView.resources.displayMetrics.density).toInt()
        if (it.thumb.isNotEmpty()) {
            com.bumptech.glide.Glide.with(h.thumb)
                .load(it.thumb)
                .transform(com.bumptech.glide.load.resource.bitmap.CenterCrop(),
                    com.bumptech.glide.load.resource.bitmap.RoundedCorners(radius))
                .into(h.thumb)
        } else {
            com.bumptech.glide.Glide.with(h.thumb).clear(h.thumb)
            h.thumb.setImageDrawable(null)
        }
        h.heart.setImageResource(if (isFav(it)) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
        h.heart.setOnClickListener { _ -> onHeart(it) }
        h.itemView.setOnClickListener { _ -> onClick(it) }
        h.itemView.setOnLongClickListener { _ -> onLongClick(it); true }
    }
}
