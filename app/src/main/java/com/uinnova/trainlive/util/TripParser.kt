package com.uinnova.trainlive.util

import android.util.Log
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripKind

/**
 * 把 12306 / 智行「添加到日历」写入的日历事件解析成 [Trip]。
 *
 * 各版本、各渠道写入的标题/描述格式差异很大，甚至座位号可能只写在
 * 日历的「扩展属性(ExtendedProperties)」里，因此这里采用「多正则 + 逐段兜底」：
 * 先拼所有可见文本（标题 + 描述 + 地点 + 扩展属性），再逐字段提取。
 */
object TripParser {

    private const val TAG = "TripParser"

    // 车次号：G/D/C/Z/T/K/S + 1~4 位数字（火车）
    private val TRAIN_NO_REGEX = Regex("""\b([GDCZTSK]\d{1,4})\b""", RegexOption.IGNORE_CASE)
    // 航班号：2 位字母航司代码 + 2~4 位数字（CA1234 / MU5678 / CZ3101）
    private val FLIGHT_NO_REGEX = Regex("""\b([A-Z]{2}\d{2,4})\b""", RegexOption.IGNORE_CASE)

    // 站名/机场对：A → B / A-B / A至B / A飞往B / 北京首都→上海浦东
    private val STATION_PAIR_REGEX = Regex(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场|国际机场)?\s*(?:→|->|—|－|-|至|到|飞往|开往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场|国际机场)?"""
    )

    /**
     * 带车厢的座位：08车12A号 / 02车厢05F / 加1车12A / 12车12A号
     * 分组：1=车厢号（可能带「加」），2=排号，3=座号字母
     */
    private val CAR_SEAT_REGEX = Regex(
        """(加?\d{1,2})\s*车(?:厢)?\s*(\d{1,3})\s*([A-Fa-f])\s*号?""",
        RegexOption.IGNORE_CASE,
    )

    /** 裸座位：12A座 / 12A号 / 05F号（必须带「座」或「号」，否则太容易误判） */
    private val BARE_SEAT_REGEX = Regex(
        """(?<![\dA-Za-z])(\d{1,3})\s*([A-Fa-f])\s*(?:座|号)""",
        RegexOption.IGNORE_CASE,
    )

    /** 「座位：xxx」「座位号 xxx」标签后的内容 */
    private val SEAT_LABEL_REGEX = Regex(
        """座\s*位\s*(?:号|编码)?\s*[:：]?\s*([^\s,，;；、|]{2,12})""",
    )

    /** 卧铺/铺位：08车12号下铺 / 5车12号中铺 */
    private val BERTH_SEAT_REGEX = Regex(
        """(加?\d{1,2})\s*车(?:厢)?\s*(\d{1,3})\s*号?\s*(上铺|中铺|下铺|上|中|下)""",
    )

    // 检票口：检票口A12 / A12检票口 / 检票口: 12
    private val GATE_REGEX = Regex(
        """(?:检票口|登机口|登机门)[:：]?\s*([A-Za-z0-9]{1,4})|([A-Za-z0-9]{1,4})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * @param eventId 日历事件 ID
     * @param title 事件标题
     * @param description 事件描述
     * @param location 事件地点
     * @param begin 开始时间（发车），毫秒
     * @param end 结束时间（到达），毫秒，0 表示无
     * @param extra 附加文本（日历扩展属性等，可能写着座位号）
     */
    fun parse(
        eventId: Long,
        title: String?,
        description: String?,
        location: String?,
        begin: Long,
        end: Long,
        extra: String? = null,
    ): Trip? {
        val allText = listOfNotNull(title, description, location, extra)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")

        // 车次优先于航班号：火车正则用单字母、航班用双字母，G1234 只会命中火车
        val trainNo: String? = TRAIN_NO_REGEX.find(allText)?.groupValues?.get(1)
            ?: FLIGHT_NO_REGEX.find(allText)?.groupValues?.get(1)
        if (trainNo == null) {
            Log.d(TAG, "跳过事件 $eventId：未识别到车次/航班 ($title)")
            return null
        }
        val kind = if (FLIGHT_NO_REGEX.matches(trainNo)) TripKind.FLIGHT else TripKind.TRAIN

        // 时间：必须有开始时间
        if (begin <= 0) {
            Log.d(TAG, "跳过事件 $eventId：无发车时间")
            return null
        }

        // 站名对
        val stationMatch = STATION_PAIR_REGEX.find(allText)
        val from = stationMatch?.groupValues?.get(1)?.trim().orEmpty()
        val to = stationMatch?.groupValues?.get(2)?.trim().orEmpty()

        // 座位、检票口
        val seat = extractSeat(allText)
        val gateMatch = GATE_REGEX.find(allText)
        val gate = (gateMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: gateMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() })?.trim().orEmpty()

        if (seat.isBlank()) {
            // 方便排查：把原文打出来（截断），确认日历里到底写没写座位
            Log.d(TAG, "事件 $eventId 未解析到座位，原文：${allText.take(160)}")
        }
        Log.d(TAG, "解析成功: $trainNo $from→$to begin=$begin seat=$seat gate=$gate")
        return Trip(
            eventId = eventId,
            trainNo = trainNo.uppercase(),
            // 解析不到就留空（卡片会显示「—」）。以前填「出发站」，结果被当成真实站名展示
            fromStation = from,
            toStation = to,
            departAt = begin,
            arriveAt = end,
            seat = seat,
            gate = gate,
            rawTitle = title.orEmpty(),
            kind = kind,
        )
    }

    /**
     * 座位号提取，按「由严到宽」三级兜底：
     *  1. 带车厢：08车12A号 → 08车12A号
     *  2. 卧铺：08车12号下铺 → 08车12号下铺
     *  3. 标签：「座位号：12A」
     *  4. 裸写：12A座 / 12A号 → 12A
     */
    fun extractSeat(text: String): String {
        if (text.isBlank()) return ""

        CAR_SEAT_REGEX.find(text)?.let { m ->
            val car = m.groupValues[1].trim().removePrefix("加").padStart(2, '0')
            val row = m.groupValues[2].trim()
            val letter = m.groupValues[3].uppercase()
            return "${car}车${row}${letter}号"
        }

        BERTH_SEAT_REGEX.find(text)?.let { m ->
            val car = m.groupValues[1].trim().removePrefix("加").padStart(2, '0')
            val row = m.groupValues[2].trim()
            val berth = m.groupValues[3].trim()
            return "${car}车${row}号${berth}"
        }

        SEAT_LABEL_REGEX.find(text)?.let { m ->
            val value = m.groupValues[1].trim()
            CAR_SEAT_REGEX.find(value)?.let { v ->
                val car = v.groupValues[1].trim().removePrefix("加").padStart(2, '0')
                return "${car}车${v.groupValues[2]}${v.groupValues[3].uppercase()}号"
            }
            BARE_SEAT_REGEX.find(value)?.let { v ->
                return "${v.groupValues[1]}${v.groupValues[2].uppercase()}"
            }
            // 「座位：12A」这种没有「座/号」后缀的
            Regex("""^(\d{1,3})\s*([A-Fa-f])$""").find(value)?.let { v ->
                return "${v.groupValues[1]}${v.groupValues[2].uppercase()}"
            }
            if (value.length in 2..10) return value
        }

        BARE_SEAT_REGEX.find(text)?.let { m ->
            return "${m.groupValues[1]}${m.groupValues[2].uppercase()}"
        }
        return ""
    }
}
