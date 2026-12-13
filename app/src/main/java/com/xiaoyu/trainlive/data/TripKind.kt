package com.xiaoyu.trainlive.data

/**
 * 实况场景类型 —— 火车 / 航班 / 电影演出 / 充电，各自一个独立开关。
 *
 * 前三类走「日历 + 读屏 + 通知」三源融合：from/to 是站点、机场或影厅场馆，
 * departAt 是发车/起飞/开场时刻。充电不走日历，由电量广播直接驱动，
 * 但它复用同一套 LiveCard 渲染，因此也放进同一个开关体系。
 */
enum class TripKind(
    val label: String,
    /** 新场景默认关：老用户升级后不会被没要的功能打扰，想用再开 */
    val defaultEnabled: Boolean = true,
) {
    TRAIN("火车"),
    FLIGHT("航班"),
    SHOW("电影演出", defaultEnabled = false),
    CHARGING("充电进度", defaultEnabled = false),
    ;

    companion object {
        fun from(name: String?): TripKind =
            values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: TRAIN
    }
}
