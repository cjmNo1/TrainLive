package com.xiaoyu.trainlive.data

/**
 * 一趟行程 / 一个实况事件。
 *
 * 两类场景共用此模型，靠 [kind] 区分：
 *  - TRAIN / FLIGHT：来自日历或订票 App 抓拍，from/to 是站点机场，departAt 是发车/起飞时刻
 */
data class Trip(
    /** 事件唯一 ID，用作通知与闹钟的唯一标识 */
    val eventId: Long,
    /** 车次 G1234 / 航班 CA1234 */
    val trainNo: String,
    /** 出发地（站点/机场） */
    val fromStation: String,
    /** 到达地（站点/机场） */
    val toStation: String,
    /** 开始时间戳（毫秒）：发车 / 起飞 */
    val departAt: Long,
    /** 结束时间戳（毫秒），解析不到则为 0 */
    val arriveAt: Long,
    /** 座位号，解析不到为空 */
    val seat: String,
    /** 检票口 / 登机口，解析不到为空 */
    val gate: String,
    /** 原始标题/正文，用于兜底展示 */
    val rawTitle: String,
    /** 场景类型，默认 TRAIN 以保证旧数据兼容 */
    val kind: TripKind = TripKind.TRAIN,
) {
    /** 是否已开始（发车/起飞） */
    fun isDeparted(now: Long = System.currentTimeMillis()): Boolean = now >= departAt

    /** 火车/航班统一提前 2 小时进入窗口 */
    fun leadMinutes(): Int = 120

    /**
     * 是否处于「活跃展示窗口」：开始前 [leadMinutes] 分钟内 ~ 票面到达后 [TAIL_AFTER_ARRIVE_MS]。
     *
     * 窗口末端特意留得很宽：票面到达时间只是**计划值**，实际列车晚点 20~40 分钟很常见。
     * 按它一到点就关窗口，会在人还在车上时把实况撤掉（13:02 发车 / 票面 14:02 到 /
     * 14:42 人没下车、实况先没了，就是这么来的）。
     */
    fun isActive(
        now: Long = System.currentTimeMillis(),
        lead: Int = leadMinutes(),
    ): Boolean {
        val windowStart = departAt - lead * 60_000L
        val windowEnd = if (arriveAt > 0) arriveAt + TAIL_AFTER_ARRIVE_MS else departAt + tailMs()
        return now in windowStart..windowEnd
    }

    /** 没有到达时间时，发车/起飞后 6 小时内算进行中（跨省高铁常有 5h+） */
    fun tailMs(): Long = 6 * 60 * 60_000L

    companion object {
        /**
         * 窗口末端：票面到达后还能挂多久。
         *
         * 早先给到 90 分钟，本意是「万一晚点，别把人还在车上时的实况撤了」。
         * 但到达时刻现在有 12306 计划表核对，准确性高；90 分钟的后果是
         * 「17:03 到站、17:14 还挂着」——用户看到的是该走不走。
         *
         * 15 分钟 = 5 分钟误差容忍（到点仍显示「已到站」）+ 10 分钟收尾，
         * 与 TripMonitorService 的 CLOCK_DONE_MS / DONE_TAIL_MS 保持一致：
         * 窗口一结束，闹钟重排也不会再把服务拉起来，避免「停→起→停」空转。
         */
        const val TAIL_AFTER_ARRIVE_MS = 15 * 60_000L
    }

    /** 距开始还有多少毫秒（已开始返回 0） */
    fun millisUntilDepart(now: Long = System.currentTimeMillis()): Long =
        (departAt - now).coerceAtLeast(0)
}
