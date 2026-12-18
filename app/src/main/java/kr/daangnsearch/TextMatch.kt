package kr.daangnsearch

/**
 * 제목에 검색어가 들어 있는지 비교할 때 쓰는 정규화.
 *  - 대소문자, 띄어쓰기, 기호 차이는 무시  ("15 프로" = "15프로")
 *  - 자주 쓰는 영어 표기는 한글로 맞춤   ("Pro" = "프로", "MacBook Air" = "맥북 에어")
 *  - 용량 표기 통일                       ("128기가" = "128GB")
 */
object TextMatch {
    private val EN_KO = mapOf(
        "iphone" to "아이폰", "ipad" to "아이패드", "macbook" to "맥북", "imac" to "아이맥", "mac" to "맥",
        "airpods" to "에어팟", "airpod" to "에어팟", "applewatch" to "애플워치", "apple" to "애플",
        "galaxy" to "갤럭시", "samsung" to "삼성", "lg" to "엘지", "buds" to "버즈", "watch" to "워치",
        "fold" to "폴드", "flip" to "플립", "note" to "노트", "tab" to "탭", "book" to "북",
        "pro" to "프로", "max" to "맥스", "air" to "에어", "mini" to "미니", "plus" to "플러스",
        "ultra" to "울트라", "pencil" to "펜슬", "dyson" to "다이슨", "nintendo" to "닌텐도",
        "switch" to "스위치", "sony" to "소니", "canon" to "캐논", "nikon" to "니콘",
        "playstation" to "플레이스테이션", "xbox" to "엑스박스", "lego" to "레고", "nike" to "나이키",
        "adidas" to "아디다스", "stokke" to "스토케", "bugaboo" to "부가부", "cybex" to "싸이벡스",
    )
    private val WORD = Regex("[a-z]+")
    private val NOT_KEEP = Regex("[^\\p{L}\\p{N}]")

    fun normalize(s: String): String {
        var t = s.lowercase()
        t = t.replace("기가바이트", "gb").replace("기가", "gb").replace("테라", "tb")
        t = WORD.replace(t) { m -> EN_KO[m.value] ?: m.value }
        return NOT_KEEP.replace(t, "")
    }

    /** 검색어를 띄어쓰기 단위로 나눠 정규화 (빈 조각 제외) */
    fun tokens(keyword: String): List<String> =
        keyword.split(Regex("\\s+")).map { normalize(it) }.filter { it.isNotEmpty() }

    /** 제목에 모든 검색어 조각이 들어 있으면 true */
    fun titleHasAll(title: String, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        val t = normalize(title)
        return tokens.all { t.contains(it) }
    }
}
