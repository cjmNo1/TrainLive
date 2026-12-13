package com.uinnova.trainlive.data

/**
 * 一趟行程（从系统日历事件解析而来）。
 *
 * 数据源：12306 App「出行服务 → 添加到日历」写入系统日历的事件。
 * 这样我们不依赖 12306 的私有接口，也不需要绑定账号 —— 完全只读系统日历。
 */
data class Trip(
    /** 日历事件 ID，用作通知的唯一标识，避免重复 */
    val eventId: Long,
    /** 车次号，如 G1234 / D5678 / K123 */
    val trainNo: String,
    /** 出发站 */
    val fromStation: String,
    /** 到达站 */
    val toStation: String,
    /** 发车时间戳（毫秒） */
    val departAt: Long,
    /** 到达时间戳（毫秒），解析不到则为 0 */
    val arriveAt: Long,
    /** 座位号，如「08车12A号」，解析不到为空 */
    val seat: String,
    /** 检票口，如「A12」，解析不到为空 */
    val gate: String,
    /** 日历事件原始标题，用于兜底展示 */
    val rawTitle: String,
) {
    /** 是否已发车 */
    fun isDeparted(now: Long = System.currentTimeMillis()): Boolean = now >= departAt

    /** 是否已到达（有到达时间时） */
    fun isArrived(now: Long = System.currentTimeMillis()): Boolean =
        arriveAt > 0 && now >= arriveAt

    /**
     * 是否处于「活跃展示窗口」：发车前 [leadMinutes] 分钟内 ~ 到达后 30 分钟内。
     * 这是胶囊出现/消失的依据。
     */
    fun isActive(now: Long = System.currentTimeMillis(), leadMinutes: Int = 120): Boolean {
        val windowStart = departAt - leadMinutes * 60_000L
        val windowEnd = if (arriveAt > 0) arriveAt + 30 * 60_000L else departAt + 3 * 60 * 60_000L
        return now in windowStart..windowEnd
    }

    /** 距发车还有多少毫秒（已发车返回 0） */
    fun millisUntilDepart(now: Long = System.currentTimeMillis()): Long =
        (departAt - now).coerceAtLeast(0)
}
