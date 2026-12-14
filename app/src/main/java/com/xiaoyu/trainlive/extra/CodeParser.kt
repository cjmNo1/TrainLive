package com.xiaoyu.trainlive.extra

/** 从通知文案里认验证码 / 取件码。纯本地正则，不联网。 */
object CodeParser {

    data class Hit(val code: String, val pickup: Boolean) {
        val label: String get() = if (pickup) "取件码" else "验证码"
    }

    /** 取件码：8-2-3012 / A1-2-3 / 1234 这种，允许 1~4 段用 - 连接 */
    private val PICKUP_AFTER = Regex(
        """(?:取件码|取货码|提货码|取餐码|取件号|取件凭证)\s*(?:为|是|:|：)?\s*([A-Za-z0-9]{1,4}(?:-[A-Za-z0-9]{1,4}){0,3})""",
        RegexOption.IGNORE_CASE,
    )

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

    fun detect(raw: String): Hit? {
        if (raw.isBlank()) return null
        val text = raw.replace('\u3000', ' ').replace(Regex("\\s+"), " ").trim()

        val pickup = if (text.contains("码") && PICKUP_AFTER.containsMatchIn(text)) {
            PICKUP_AFTER.find(text)?.let { sanitizePickup(it.groupValues[1]) }
        } else null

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
            pickup != null && verify != null -> {
                val pIdx = text.indexOf(pickup)
                val vIdx = text.indexOf(verify)
                if (pIdx in 0..<vIdx || vIdx < 0) Hit(pickup, true) else Hit(verify, false)
            }
            pickup != null -> Hit(pickup, true)
            verify != null -> Hit(verify, false)
            else -> null
        }
    }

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
