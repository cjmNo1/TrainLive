package com.xiaoyu.trainlive.notification

import com.xiaoyu.trainlive.data.TripKind

/**
 * 实况卡片的一次「关键节点快照」。
 *
 * 与 [com.xiaoyu.trainlive.data.Trip] 解耦：Trip 是数据，LiveCard 是「这一刻要画什么」。
 * LiveCapsule 只负责按这个结构渲染，不再关心状态机。
 *
 * 所有字段都是「关键节点才变」的静态值（不含逐秒倒计时），
 * 因此 [signature] 可直接用作通知去重依据，天然避免周期性弹窗。
 */
data class LiveCard(
    /** 车次 / 航班号，如 G2483 */
    val trainNo: String = "",
    /** 区间，如「北京南 → 上海虹桥」 */
    val route: String = "",
    /** 座位号，如「08车12A号」；为空表示未抓到 */
    val seat: String = "",
    /** 检票口 / 登机口编号，如「3」 */
    val gate: String = "",
    /** 检票口 / 登机口 的称谓 */
    val gateLabel: String = "检票口",
    /** 状态完整文案，如「正在检票 · 尽快进站」 */
    val statusLabel: String = "",
    /** 状态短标签，如「正在检票」（卡片标题行用） */
    val statusShort: String = "",
    /** 发车 / 起飞时刻，如「13:02」 */
    val timeText: String = "",
    /** 状态色（ARGB 字符串），驱动胶囊底色 */
    val statusColor: String = "#FF6D00",
    /** true=航班（卡片用飞机图标、登机口称谓），false=火车（火车图标、检票口） */
    val isFlight: Boolean = false,
    /** 出发站 / 机场，如「唐山」 */
    val fromStation: String = "",
    /** 到达站 / 机场，如「天津」 */
    val toStation: String = "",
    /** 到达时刻，如「20:30」；为空则只显示出发时间 */
    val arriveTimeText: String = "",
    /**
     * 行程进度 0..100，驱动卡片里的轨道填充。
     *
     * 在 [signature] 里只取 `progress / 10`：轨道能跟着时间走，
     * 但一条 4 小时的车程只刷新十来次，不会退回「10 秒一弹」。
     */
    val progress: Int = 0,
    /**
     * 座位行右侧的补充文案：未发车时是「检票口 3」，上车后换成
     * 「还有 1 小时 45 分」/「还有 35 分钟」。上车后检票口已经没有意义，
     * 剩余时间才是唯一关心的信息，所以不足一小时也照样给真实分钟数，
     * 不再用「还有半小时」这种和实际对不上的笼统说法。
     */
    val trailing: String = "",
    /**
     * 航班登机时间（如 07:50）与值机柜台（如 F01），来自航旅纵横通知，没有则为空。
     */
    val boardingTime: String = "",
    val counter: String = "",
    /** 航班到达行李转盘（如 5），来自航旅纵横通知，没有则为空 */
    val baggage: String = "",
    /**
     * 场景类型：决定图标（火车/飞机/电影）与文案里的动词。
     */
    val scene: TripKind = TripKind.TRAIN,
) {
    /** 内容签名：用于「只在关键节点 notify」的去重 */
    fun signature(): String =
        "$trainNo|$route|$seat|$gate|$statusLabel|$statusShort|$timeText|$statusColor|" +
            "$fromStation|$toStation|$arriveTimeText|$trailing|$boardingTime|$counter|" +
            "${progress / 10}|${scene.name}"

    /**
     * 关键信息签名：状态、车次、座位、检票口、到达时刻。
     *
     * 不含 [trailing]（剩余时长）与 [progress] —— 这两项每几分钟就会变一次，
     * 属于「该更新但不该吵人」。签名相同即静默刷新（不响铃、不震动），
     * 只有进出站、开车、到站这类真变化才正常提醒。
     */
    fun keySignature(): String =
        "$trainNo|$route|$seat|$gate|$statusLabel|$statusShort|$timeText|$arriveTimeText|" +
            "$boardingTime|$counter|$baggage|${scene.name}"

    /**
     * 「几点到」里那个动词。
     *
     * 火车写「到」，航班写「落地」—— 飞机上说「几点到」也行，但落地才是
     * 乘客真正在等的那一刻（滑行、靠桥都还在后面）；这个 App 其它地方
     * 已经在用「即将降落 / 已落地」，这里跟着统一，免得同一趟航班上
     * 状态叫「即将降落」、时间却写「21:37 到」。
     *
     * 演出是「散场」，跟各自场景的说法保持一致。
     */
    val arriveVerb: String get() = when {
        scene == TripKind.FLIGHT || isFlight -> "落地"
        scene == TripKind.SHOW -> "散场"
        else -> "到达"
    }

    /** 折叠态单行文案：G2483 北京南→上海虹桥 · 13:02 */
    fun singleLine(): String = buildString {
        if (trainNo.isNotBlank()) append(trainNo)
        if (route.isNotBlank()) {
            if (isNotEmpty()) append("  ")
            append(route)
        }
        // 上车后优先显示到达时刻
        val clock = if (progress > 0 && arriveTimeText.isNotBlank()) {
            "$arriveTimeText $arriveVerb"
        } else {
            timeText
        }
        if (clock.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(clock)
        }
    }
}
