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
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var etKeyword: EditText
    private lateinit var btnSearch: Button
    private lateinit var rbFull: RadioButton
    private lateinit var btnRegion: Button
    private lateinit var btnSort: Button
    private lateinit var tvEstimate: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var pbar: ProgressBar
    private val adapter = ResultAdapter()

    private val main = Handler(Looper.getMainLooper())
    private val store = LinkedHashMap<String, Item>()
    private var search: NationwideSearch? = null
    private lateinit var saved: SavedStore
    private var currentMeta: SavedMeta? = null
    private var lastAutoSave = 0L
    private var startedAt = 0L
    private var lastSkipped = 0
    private var etaText = ""
    private var dirty = false

    // 지역 선택 (비어 있으면 전부)
    // 선택한 시·군·구 (시도, 시군구). 처음엔 전국 전체.
    private val selSgg = LinkedHashSet<Pair<String, String>>()

    // 필터/설정
    private var minPrice: Long? = null
    private var maxPrice: Long? = null
    private var onSaleOnly = true
    private var includeInstant = true
    private var titleOnly = false
    private var exclude = ""
    private var intervalMs = 3000L   // 지역 전환 최소 간격
    private var smart = false
    private var sortMode = 0      // 0 최신순, 1 낮은 가격순, 2 높은 가격순

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Regions.load(this)
        saved = SavedStore(this)
        loadRegionSel()
        loadPrefs()

        etKeyword = findViewById(R.id.etKeyword)
        btnSearch = findViewById(R.id.btnSearch)
        rbFull = findViewById(R.id.rbFull)
        btnRegion = findViewById(R.id.btnRegion)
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

        btnSearch.setOnClickListener { if (search == null) startSearch() else stopSearch() }
        etKeyword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { if (search == null) startSearch(); true } else false
        }
        findViewById<RadioButton>(R.id.rbQuick).setOnCheckedChangeListener { _, _ -> updateEstimate() }
        rbFull.setOnCheckedChangeListener { _, _ -> updateEstimate() }
        btnRegion.setOnClickListener { showRegionDialog() }
        findViewById<Button>(R.id.btnFilter).setOnClickListener { showFilterDialog() }
        btnSort.setOnClickListener {
            sortMode = (sortMode + 1) % 3
            btnSort.text = arrayOf("최신순", "낮은 가격순", "높은 가격순")[sortMode]
            refresh()
        }
        findViewById<Button>(R.id.btnShare).setOnClickListener { shareCsv() }
        findViewById<Button>(R.id.btnSaved).setOnClickListener { showSavedDialog() }

        tvStatus.text = "검색어를 입력하고 [검색]을 누르세요. 결과를 누르면 당근 페이지가 열리고, 길게 누르면 내용을 볼 수 있어요."
        updateRegionButton()
        updateEstimate()
    }

    override fun onDestroy() {
        search?.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 검색
    private fun selectedRegions(): List<Region> {
        val pool = if (rbFull.isChecked) Regions.full else Regions.quick
        return pool.filter { (it.sido to it.sgg) in selSgg }
    }

    private fun startSearch() {
        val kw = etKeyword.text.toString().trim()
        if (kw.isEmpty()) { toast("검색어를 입력해 주세요."); return }
        val regions = selectedRegions()
        if (regions.isEmpty()) { toast("검색할 지역을 골라 주세요."); return }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(etKeyword.windowToken, 0)

        store.clear()
        etaText = ""
        refresh()
        val now = System.currentTimeMillis()
        currentMeta = SavedMeta(now.toString(), kw, if (rbFull.isChecked) "full" else "quick",
            btnRegion.text.toString().removePrefix("지역: "), now, 0, false)
        lastAutoSave = now
        pbar.max = regions.size
        pbar.progress = 0
        startedAt = System.currentTimeMillis()
        btnSearch.text = "중지"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvLog.text = "'$kw' 검색 시작: ${"%,d".format(regions.size)}개 지역"

        val s = NationwideSearch(kw, regions, intervalMs, smart && rbFull.isChecked, object : SearchListener {
            override fun onItems(items: List<Item>) = main.post {
                for (it in items) if (it.key.isNotEmpty() && !store.containsKey(it.key)) { store[it.key] = it; dirty = true }
            }.let { }

            override fun onLog(msg: String) = main.post { tvLog.text = msg }.let { }

            override fun onProgress(done: Int, total: Int) = main.post {
                pbar.progress = done
                val el = System.currentTimeMillis() - startedAt
                val left = total - done
                etaText = if (done >= 3 && left > 0) {
                    val eta = el / 1000.0 / done * left
                    " · 진행 ${"%,d".format(done)}/${"%,d".format(total)} · 남은 시간 약 " +
                            (if (eta >= 90) "${(eta / 60).toInt()}분" else "${eta.toInt()}초")
                } else " · 진행 ${"%,d".format(done)}/${"%,d".format(total)}"
                dirty = true
            }.let { }

            override fun onFinished(stopped: Boolean) = main.post {
                lastSkipped = search?.skippedCount ?: 0
                search = null
                etaText = ""
                btnSearch.text = "검색"
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val took = (System.currentTimeMillis() - startedAt) / 1000
                val sk = search?.skippedCount ?: lastSkipped
                saveCurrent(complete = !stopped)
                tvLog.text = (if (stopped) "중지됨" else "완료") + " · 저장됨 · " +
                        (if (took >= 90) "${took / 60}분 ${took % 60}초" else "${took}초") +
                        " · 수집 ${"%,d".format(store.size)}건" + (if (sk > 0) " · 겹치는 동네 ${"%,d".format(sk)}곳 건너뜀" else "")
                refresh()
            }.let { }
        })
        search = s
        s.start()
        main.post(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (dirty) { dirty = false; refresh() }
            if (search != null && System.currentTimeMillis() - lastAutoSave > 20_000) saveCurrent(complete = false)
            if (search != null) main.postDelayed(this, 600)
        }
    }

    private fun stopSearch() {
        search?.stop()
        tvLog.text = "중지 요청… 진행 중인 지역까지만 마치고 멈춰요."
    }

    // ------------------------------------------------------------------ 목록
    private fun filtered(): List<Item> {
        val tokens = etKeyword.text.toString().lowercase().split(" ").filter { it.isNotBlank() }
        val ex = exclude.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val out = store.values.filter { it ->
            if (it.instant && !includeInstant) return@filter false
            if (onSaleOnly && it.status != "판매중" && it.status.isNotEmpty()) return@filter false
            val p = it.price
            if (minPrice != null && (p == null || p < minPrice!!)) return@filter false
            if (maxPrice != null && (p == null || p > maxPrice!!)) return@filter false
            val t = it.title.lowercase()
            if (titleOnly && !tokens.all { k -> t.contains(k) }) return@filter false
            if (ex.any { w -> t.contains(w) }) return@filter false
            true
        }
        return when (sortMode) {
            1 -> out.sortedBy { it.price ?: Long.MAX_VALUE }
            2 -> out.sortedByDescending { it.price ?: -1L }
            else -> out.sortedByDescending { it.time }
        }
    }

    private fun refresh() {
        val items = filtered()
        adapter.submit(items)
        val local = items.count { !it.instant }
        tvStatus.text = "표시 ${"%,d".format(items.size)}건 (직거래 ${"%,d".format(local)} · 바로구매 " +
                "${"%,d".format(items.size - local)}) / 수집 ${"%,d".format(store.size)}건$etaText"
    }

    // ------------------------------------------------------------------ 지역 선택
    private fun updateRegionButton() {
        val all = Regions.sggOrder
        val fullSidos = Regions.sidoOrder.filter { sd -> all.filter { it.first == sd }.all { it in selSgg } }
        val partial = selSgg.filter { it.first !in fullSidos }
        btnRegion.text = when {
            selSgg.isEmpty() -> "지역: 선택 안 함"
            selSgg.size == all.size -> "지역: 전국"
            partial.isEmpty() && fullSidos.size <= 3 -> "지역: " + fullSidos.joinToString(",")
            fullSidos.isEmpty() && partial.size <= 2 -> "지역: " + partial.joinToString(",") { "${it.first} ${it.second}" }
            else -> "지역: ${"%,d".format(selSgg.size)}개 시·군·구"
        }
    }

    private fun loadRegionSel() {
        val saved = getSharedPreferences("settings", MODE_PRIVATE).getString("regionSel", null)
        selSgg.clear()
        if (saved == null) { selSgg.addAll(Regions.sggOrder); return }
        val want = saved.split("\n").toSet()
        Regions.sggOrder.filter { "${it.first}|${it.second}" in want }.forEach { selSgg.add(it) }
    }

    private fun saveRegionSel() {
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putString("regionSel", selSgg.joinToString("\n") { "${it.first}|${it.second}" }).apply()
    }

    /** 시·도와 시·군·구를 한 화면에서 고르는 창. 시·도를 누르면 펼쳐지고, 체크하면 그 안의 시·군·구가 전부 선택돼요. */
    private fun showRegionDialog() {
        val dp = resources.displayMetrics.density
        val pick = LinkedHashSet(selSgg)
        val bySido = Regions.sidoOrder.associateWith { sd -> Regions.sggOrder.filter { it.first == sd } }
        val expanded = HashSet<String>()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val summary = TextView(this).apply {
            textSize = 13f; setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0) }
        val scroll = android.widget.ScrollView(this).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.55).toInt())
        }
        root.addView(summary)
        root.addView(scroll)

        lateinit var render: () -> Unit
        render = {
            list.removeAllViews()
            for (sd in Regions.sidoOrder) {
                val sggs = bySido.getValue(sd)
                val n = sggs.count { it in pick }
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                val cb = CheckBox(this).apply {
                    text = sd
                    textSize = 16f
                    isChecked = n == sggs.size
                    setOnClickListener {
                        if (n == sggs.size) pick.removeAll(sggs.toSet()) else pick.addAll(sggs)
                        render()
                    }
                }
                val info = TextView(this).apply {
                    text = (if (n in 1 until sggs.size) "  ${n}/${sggs.size}곳  " else "  ${sggs.size}곳  ") +
                            (if (sd in expanded) "▲ 접기" else "▼ 시·군·구")
                    textSize = 13f
                    setTextColor(if (n in 1 until sggs.size) 0xFFE8590C.toInt() else 0xFF777777.toInt())
                    gravity = android.view.Gravity.END
                    setPadding(0, (10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        if (!expanded.add(sd)) expanded.remove(sd)
                        render()
                    }
                }
                row.addView(cb); row.addView(info)
                list.addView(row)
                if (sd in expanded) {
                    var line: LinearLayout? = null
                    sggs.forEachIndexed { i, p ->
                        if (i % 2 == 0) {
                            line = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setPadding((28 * dp).toInt(), 0, 0, 0)
                            }
                            list.addView(line)
                        }
                        line!!.addView(CheckBox(this).apply {
                            text = p.second
                            textSize = 14f
                            isChecked = p in pick
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            setOnClickListener {
                                if (p in pick) pick.remove(p) else pick.add(p)
                                render()
                            }
                        })
                    }
                    if (sggs.size % 2 == 1) line!!.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                }
            }
            summary.text = when (pick.size) {
                0 -> "선택한 지역이 없어요"
                Regions.sggOrder.size -> "전국 선택됨 (시·도를 누르면 전체 선택/해제, ▼를 누르면 시·군·구)"
                else -> "${"%,d".format(pick.size)}개 시·군·구 선택됨"
            }
        }

        val y = scroll.scrollY
        render()
        scroll.scrollTo(0, y)

        val dialog = AlertDialog.Builder(this)
            .setTitle("검색할 지역")
            .setView(root)
            .setPositiveButton("확인") { _, _ ->
                selSgg.clear(); selSgg.addAll(Regions.sggOrder.filter { it in pick })
                saveRegionSel(); updateRegionButton(); updateEstimate()
            }
            .setNeutralButton("전국", null)
            .setNegativeButton("전체 해제", null)
            .create()
        dialog.setOnShowListener {
            // 이 두 버튼은 창을 닫지 않고 선택만 바꿔요
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { pick.addAll(Regions.sggOrder); render() }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { pick.clear(); render() }
        }
        dialog.show()
    }

    private fun updateEstimate() {
        val n = selectedRegions().size
        val per = intervalMs / 1000.0 + 0.3
        fun fmt(x: Double) = when {
            x >= 5400 -> "%.1f시간".format(x / 3600)
            x >= 90 -> "${(x / 60).toInt()}분"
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
        val cbTitle = CheckBox(this).apply { text = "제목에 검색어 포함만"; isChecked = titleOnly }
        val etEx = EditText(this).apply { hint = "제외어 (쉼표로 구분, 예: 케이스,충전기)"; setText(exclude) }
        val tvAdv = TextView(this).apply { text = "\n고급 설정"; textSize = 13f }
        val cbSmart = CheckBox(this).apply { text = "전체 동네: 겹치는 동네 건너뛰기 (빠르지만 일부 누락)"; isChecked = smart }
        val tvDelay = TextView(this).apply { text = "지역 전환 간격 (초, 2 이상 · 기본 3)"; textSize = 12f }
        val etDelay = EditText(this).apply {
            hint = "3"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText((intervalMs / 1000.0).toString())
        }
        listOf(etMin, etMax, cbSale, cbInstant, cbTitle, etEx, tvAdv, cbSmart, tvDelay, etDelay).forEach { box.addView(it) }
        val scroll = android.widget.ScrollView(this).apply { addView(box) }

        AlertDialog.Builder(this)
            .setTitle("필터")
            .setView(scroll)
            .setPositiveButton("적용") { _, _ ->
                minPrice = etMin.text.toString().replace(",", "").toLongOrNull()
                maxPrice = etMax.text.toString().replace(",", "").toLongOrNull()
                onSaleOnly = cbSale.isChecked
                includeInstant = cbInstant.isChecked
                titleOnly = cbTitle.isChecked
                exclude = etEx.text.toString()
                intervalMs = ((etDelay.text.toString().toDoubleOrNull() ?: 3.0).coerceIn(2.0, 30.0) * 1000).toLong()
                smart = cbSmart.isChecked
                savePrefs(); updateEstimate(); refresh()
            }
            .setNeutralButton("초기화") { _, _ ->
                minPrice = null; maxPrice = null; onSaleOnly = true; includeInstant = true
                titleOnly = false; exclude = ""; intervalMs = 3000; smart = false
                savePrefs(); updateEstimate(); refresh()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("settings", MODE_PRIVATE)
        onSaleOnly = p.getBoolean("onSale", true)
        includeInstant = p.getBoolean("instant", true)
        titleOnly = p.getBoolean("titleOnly", false)
        exclude = p.getString("exclude", "") ?: ""
        intervalMs = p.getLong("interval3", 3000)
        smart = p.getBoolean("smart3", false)
    }

    private fun savePrefs() {
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putBoolean("onSale", onSaleOnly).putBoolean("instant", includeInstant)
            .putBoolean("titleOnly", titleOnly).putString("exclude", exclude)
            .putLong("interval3", intervalMs).putBoolean("smart3", smart).apply()
    }

    // ------------------------------------------------------------------ 저장
    private fun saveCurrent(complete: Boolean) {
        val m = currentMeta ?: return
        lastAutoSave = System.currentTimeMillis()
        val snapshot = ArrayList(store.values)
        val meta = m.copy(savedAt = lastAutoSave, count = snapshot.size, complete = complete)
        currentMeta = meta
        saved.saveAsync(meta, snapshot)
    }

    private fun showSaved(meta: SavedMeta, items: List<Item>) {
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

    private fun shareCsv() {
        val items = filtered()
        if (items.isEmpty()) { toast("공유할 결과가 없어요."); return }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA)
        fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        val sb = StringBuilder("﻿제목,가격,동네,검색 기준 지역,등록/끌올,상태,구분,링크\n")
        for (i in items) {
            sb.append(listOf(q(i.title), i.price?.toString() ?: "", q(i.dong), q(i.area),
                if (i.time > 0) fmt.format(Date(i.time)) else "", i.status,
                if (i.instant) "바로구매" else "직거래", i.url).joinToString(",")).append('\n')
        }
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        val kw = etKeyword.text.toString().trim().ifEmpty { "검색" }.replace(Regex("[^\\p{L}\\p{N} _-]"), "")
        val f = File(dir, "당근_${kw}_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.KOREA).format(Date())}.csv")
        f.writeText(sb.toString(), Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "검색 결과 공유"))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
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

    class VH(v: View) : RecyclerView.ViewHolder(v) {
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
        h.itemView.setOnClickListener { _ -> onClick(it) }
        h.itemView.setOnLongClickListener { _ -> onLongClick(it); true }
    }
}
