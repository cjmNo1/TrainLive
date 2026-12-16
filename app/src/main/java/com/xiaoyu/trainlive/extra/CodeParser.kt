package com.xiaoyu.trainlive.extra

/** 从通知文案里认验证码 / 取件码。纯本地正则，不联网。 */
object CodeParser {

    data class Hit(
        val code: String,
        val pickup: Boolean,
        /** 取件码可能一次收到多个（如菜鸟驿站「取件码为8-5-4978, 2-2-1859等」）。
         *  第一个即 [code]，用于胶囊与主显示；全量用于卡片逐条展示与一并复制。 */
        val codes: List<String> = listOf(code),
    ) {
        val label: String get() = if (pickup) "取件码" else "验证码"
        val count: Int get() = codes.size
    }

    /** 单个码本体：8-2-3012 / A1-2-3 / 97798167（熊猫柜 8 位纯数字）这种，单段放宽到 1~8 位、最多 4 段 */
    private const val CODE = "[A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){0,3}"

    /** 码与码之间的分隔：逗号/顿号/分号、「和/及」、或单纯空白 */
    private const val SEP = "(?:\\s*[,，、;；]\\s*|\\s*(?:和|及)\\s*|\\s+)"

    /** 取件码整串：关键词 + 可选引导词 + 一串码（覆盖「为A, B等」「分别是A和B」「A、B、C」） */
    private val PICKUP_AFTER = Regex(
        """(?:取件码|取货码|提货码|取餐码|取件号|取件凭证)\s*(?:分别是|分别为|是|为|[:：])?\s*($CODE(?:$SEP$CODE)*)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 取件码倒装句：「凭B-1941取货」「请凭57-58-2964到XX取件」「凭A528-99到XX领取」。
     * 码在「凭」之后、动作词之前，中间可夹地址/格口/单号尾号等文字（不含字母数字，避免吞进地址里的编号）。
     * 申通/韵达/中通/极兔/邮政大量用此句式，必须支持。
     */
    private val PICKUP_BEFORE = Regex(
        """凭\s*($CODE(?:$SEP$CODE)*)[^0-9A-Za-z]{0,30}?(?:取件|取货|领取)""",
        RegexOption.IGNORE_CASE,
    )

    private val CODE_RE = Regex(CODE)

    /** 验证码：关键词在前的阿拉伯数字（允许 123 456 这种中间带空格） */
    private val VERIFY_AFTER = Regex(
        """(?:验证码|校验码|动态码|确认码|安全码|登录码|注册码)\s*(?:为|是|:|：)?\s*([0-9](?:\s?[0-9]){3,7})""",
    )

    /** 字母数字混合验证码（G-123456 之类先按 4~8 位字母数字收，后面校验至少含 2 个数字） */
    private val VERIFY_AFTER_ALNUM = Regex(
        """(?:验证码|校验码|动态码|确认码|安全码|登录码|注册码)\s*(?:为|是|:|：)?\s*([A-Za-z0-9]{4,8})""",
        RegexOption.IGNORE_CASE,
    )

    /** 倒装句：「123456 是您的登录验证码」 */
    private val VERIFY_BEFORE = Regex(
        """(?<![0-9])([0-9](?:\s?[0-9]){3,7})(?![0-9])[^0-9]{0,10}(?:验证码|校验码|动态码|确认码)""",
    )

    /** 返回检测到的码：取件码会返回全部（可能多个），验证码只取一个。 */
    fun detectAll(raw: String): Hit? {
        if (raw.isBlank()) return null
        val text = raw.replace('\u3000', ' ').replace(Regex("\\s+"), " ").trim()

        fun pickFrom(pattern: Regex): List<String>? =
            pattern.find(text)?.groupValues?.get(1)
                ?.let { CODE_RE.findAll(it).map { m -> sanitizePickup(m.value) }.filterNotNull().distinct().toList() }
                ?.filter { it.isNotEmpty() }

        // 先匹配「取件码A」关键词式；没有再试「凭A取货」倒装句
        val pickupCodes = when {
            text.contains("码") && PICKUP_AFTER.containsMatchIn(text) -> pickFrom(PICKUP_AFTER)
            PICKUP_BEFORE.containsMatchIn(text) -> pickFrom(PICKUP_BEFORE)
            else -> null
        }

        val verifyAfter = if (VERIFY_AFTER.containsMatchIn(text)) {
            VERIFY_AFTER.find(text)?.groupValues?.get(1)?.replace(" ", "")
        } else null
        val verifyAlnum = if (verifyAfter == null && VERIFY_AFTER_ALNUM.containsMatchIn(text)) {
            VERIFY_AFTER_ALNUM.find(text)?.groupValues?.get(1)?.let { v ->
                if (v.count { it.isDigit() } >= 2 && v.any { it.isLetter() }) v else null
            }
        } else null
        val verifyBefore = if (verifyAfter == null && verifyAlnum == null && VERIFY_BEFORE.containsMatchIn(text)) {
            VERIFY_BEFORE.find(text)?.groupValues?.get(1)?.replace(" ", "")
        } else null
        val verify = (verifyAfter ?: verifyAlnum ?: verifyBefore)?.takeIf { validVerify(it) }

        // 两种都有时取在原文里更靠前的那个
        return when {
            !pickupCodes.isNullOrEmpty() && verify != null -> {
                val pIdx = text.indexOf(pickupCodes[0])
                val vIdx = text.indexOf(verify)
                if (pIdx in 0..<vIdx || vIdx < 0) Hit(pickupCodes[0], true, pickupCodes)
                else Hit(verify, false)
            }
            !pickupCodes.isNullOrEmpty() -> Hit(pickupCodes[0], true, pickupCodes)
            verify != null -> Hit(verify, false)
            else -> null
        }
    }

    /** 兼容旧调用：只返回第一个码。 */
    fun detect(raw: String): Hit? = detectAll(raw)

    private fun sanitizePickup(raw: String): String? {
        val s = raw.trim().trim('-')
        if (s.length < 3 || s.length > 12) return null
        if (s.none { it.isDigit() }) return null
        // 全是数字且太长（手机号/日期/订单号）不当作取件码
        if (s.all { it.isDigit() } && s.length > 8) return null
        return s
    }

    private fun validVerify(s: String): Boolean {
        if (s.length !in 4..8) return false
        if (s.none { it.isDigit() }) return false
        // 纯数字时至少 4 位；混合时至少 2 位数字
        return if (s.all { it.isDigit() }) s.length >= 4 else s.count { it.isDigit() } >= 2
    }
}
