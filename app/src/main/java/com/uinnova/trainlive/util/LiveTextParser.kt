package com.uinnova.trainlive.util

import android.util.Log
import com.uinnova.trainlive.data.Trip
import com.uinnova.trainlive.data.TripKind
import com.uinnova.trainlive.data.TripLiveState
import com.uinnova.trainlive.data.TripStatus
import java.util.Calendar

/**
 * 从「屏幕文字」或「通知文字」中解析实况动态 / 完整事件。
 *
 * 一套解析器按号段格式自动分流四类场景：
 *   - 火车：G/D/C/Z/T/S/K + 数字（G1234）
 *   - 航班：2 位航司代码 + 数字（CA1234 / MU5678）
 *   - 会议：腾讯会议号（9~11 位纯数字，带"会议/入会"上下文）或 meeting.tencent.com/xxx 链接
 *   - 快递：SF/JD/YT/ZTO 等 2 字母前缀 + 8~14 位数字（SF1234567890）
 *
 * 全部本地正则，不联网、不调 AI、零 Key。
 */
object LiveTextParser {

    private const val TAG = "LiveTextParser"

    // —— 交通 ——
    private val TRAIN_NO_REGEX = Regex("""\b([GDCZTSK]\d{1,4})\b""", RegexOption.IGNORE_CASE)
    private val FLIGHT_NO_REGEX = Regex("""\b([A-Z]{2}\d{2,4})\b""", RegexOption.IGNORE_CASE)

    // —— 会议：腾讯会议链接 meeting.tencent.com/dm/xxx 或 /p/xxx；会议号 9~11 位 ——
    private val MEETING_LINK_REGEX = Regex("""meeting\.tencent\.com/(?:dm|p|web)/?(\d{6,12})""", RegexOption.IGNORE_CASE)
    private val MEETING_ID_REGEX = Regex("""(?:会议号|会议ID|入会号|meeting\s*id)[:：]?\s*(\d{6,12})""", RegexOption.IGNORE_CASE)
    // 上下文含"会议"时的 9~11 位数字串（微信/企微卡片常见「xxx 的腾讯会议 123456789」）
    private val MEETING_CTX_REGEX = Regex("""(?:腾讯会议|企业微信会议|视频会议|线上会议)[^\d]{0,12}(\d{9,11})""")

    // —— 快递单号：SF / JD / YT / ZTO / YD / STO / JT / EMS + 数字，或纯 12~14 位数字 ——
    private val EXPRESS_NO_REGEX = Regex(
        """\b((?:SF|JD|YT|ZTO|YD|STO|JT|EMS|YT|DBL|HTKY)\d{8,14})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EXPRESS_PLAIN_REGEX = Regex("""(?<!\d)(\d{12,14})(?!\d)""")

    // —— 交通状态 ——
    private val GATE_REGEX = Regex(
        """(?:检票口[号]?|登机口|登机门)[:：]?\s*([A-Za-z0-9]{1,5})|([A-Za-z0-9]{1,5})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )
    private val COUNTER_REGEX = Regex("""(?:值机柜台|柜台)[:：]?\s*([A-Za-z0-9]{1,6})""")
    private val BAGGAGE_REGEX = Regex("""(?:行李转盘|转盘)[:：]?\s*([A-Za-z0-9]{1,4})""")
    private val DELAY_REGEX = Regex("""(?:晚点|延误|推迟)\s*约?\s*(\d{1,3})\s*(?:分|分钟)""")
    private val ON_TIME_REGEX = Regex("""(?:正点|准点|正点起飞|正点发车)""")
    private val CHECKING_REGEX = Regex("""开始检票|正在检票|检票中|已开始检票|即将检票|检票口已开""")
    private val BOARDING_REGEX = Regex("""开始登机|正在登机|登机中|即将登机|可以登机|登机口已开""")
    private val CHECKIN_REGEX = Regex("""值机中|开放值机|值机柜台|开始值机|可以值机""")
    private val SECURITY_REGEX = Regex("""已过安检|通过安检|安检完成""")
    private val TAKEOFF_REGEX = Regex("""已起飞|已经起飞|起飞了|航班起飞""")
    private val LANDED_REGEX = Regex("""已落地|已经落地|航班到达|已到达""")
    private val BAGGAGE_STATUS_REGEX = Regex("""行李转盘|行李提取|取行李""")
    private val CANCELLED_REGEX = Regex("""航班取消|列车停运|已取消|取消航班|取消乘车|会议取消""")
    private val DEPARTED_REGEX = Regex("""已发车|列车已开|已开车|停止检票|已出站""")
    private val WAITING_REGEX = Regex("""候车|待检票|正在候车|候机|正在候机""")

    // —— 会议状态 ——
    private val MEETING_END_REGEX = Regex("""会议结束|已结束|会议已结束|散会""")
    private val MEETING_ON_REGEX = Regex("""会议进行中|正在开会|会议已开始|已入会|会议开始""")
    private val MEETING_SOON_REGEX = Regex("""会议即将开始|即将开会|会议马上开始|准备入会""")

    // —— 快递状态 ——
    private val EXP_DELIVERED_REGEX = Regex("""已签收|签收成功|已投递|已取件|签收人""")
    private val EXP_DELIVERING_REGEX = Regex("""派送中|正在派送|派件中|快递员.{0,6}派送|正在配送|配送中""")
    private val EXP_TRANSIT_REGEX = Regex("""运输中|已发出|在途|转运中|已揽收|已收件|到达.{0,4}网点""")
    private val PICKUP_CODE_REGEX = Regex("""(?:取件码|取货码|提取码)[:：]?\s*([A-Za-z0-9]{4,8})""")

    // —— 时间/地点解析 ——
    private val STATION_PAIR_REGEX = Regex(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场)?\s*(?:→|->|—|－|至|到|发往|开往|飞往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场)?"""
    )
    private val TIME_REGEX = Regex("""(\d{1,2})[:：](\d{2})|(\d{1,2})点(\d{2})分?""")
    private val DATE_REGEX = Regex("""(\d{1,2})[月/-](\d{1,2})[日]?""")
    private val SEAT_REGEX = Regex("""(\d{1,2}\s*车\s*\d{1,3}\s*[A-F]?\s*号?|\d{1,2}[A-F]\s*座?)""")

    /** 识别到的号 + 场景：按「交通 → 会议 → 快递」优先级，避免互相误吞 */
    private data class Code(val no: String, val kind: TripKind)

    private fun findCode(compact: String): Code? {
        TRAIN_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()?.let { return Code(it, TripKind.TRAIN) }
        FLIGHT_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()?.let { return Code(it, TripKind.FLIGHT) }
        MEETING_LINK_REGEX.find(compact)?.groupValues?.get(1)?.let { return Code(it, TripKind.MEETING) }
        MEETING_ID_REGEX.find(compact)?.groupValues?.get(1)?.let { return Code(it, TripKind.MEETING) }
        MEETING_CTX_REGEX.find(compact)?.groupValues?.get(1)?.let { return Code(it, TripKind.MEETING) }
        EXPRESS_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()?.let { return Code(it, TripKind.EXPRESS) }
        // 纯数字快递单号需谨慎：仅在含快递上下文时才认
        if (compact.contains("快递") || compact.contains("包裹") || compact.contains("运单")) {
            EXPRESS_PLAIN_REGEX.find(compact)?.groupValues?.get(1)?.let { return Code(it, TripKind.EXPRESS) }
        }
        return null
    }

    private fun isFlight(code: String) = FLIGHT_NO_REGEX.matches(code)

    /**
     * 解析动态状态：屏幕/通知文字 → 结构化状态（四类通用）。
     * @return 连票号都抓不到返回 null
     */
    fun parse(text: String, source: String): TripLiveState? {
        if (text.isBlank()) return null
        val compact = text.replace(Regex("\\s+"), " ")

        val code = findCode(compact) ?: run {
            Log.d(TAG, "未识别票号，跳过: ${compact.take(60)}")
            return null
        }

        val (status, gate, delay, note) = when (code.kind) {
            TripKind.TRAIN, TripKind.FLIGHT -> parseTransport(compact, code)
            TripKind.MEETING -> parseMeetingState(compact)
            TripKind.EXPRESS -> parseExpressState(compact)
        }

        Log.d(TAG, "解析成功 [${code.kind}][$source]: ${code.no} status=$status gate=$gate")
        return TripLiveState(
            trainNo = code.no,
            gate = gate,
            delayMinutes = delay,
            status = status,
            note = note,
            source = source,
            kind = code.kind,
        )
    }

    /** 火车/航班状态解析 */
    private fun parseTransport(compact: String, code: Code): Parsed {
        val flight = code.kind == TripKind.FLIGHT
        val gateMatch = GATE_REGEX.find(compact)
        val gate = (gateMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: gateMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() })?.uppercase().orEmpty()
        val counter = COUNTER_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()
        val baggage = BAGGAGE_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()
        val delay = DELAY_REGEX.find(compact)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val hasDelayWord = compact.contains("晚点") || compact.contains("延误") || compact.contains("推迟")

        val status = when {
            CANCELLED_REGEX.containsMatchIn(compact) -> TripStatus.CANCELLED
            flight && BAGGAGE_STATUS_REGEX.containsMatchIn(compact) -> TripStatus.BAGGAGE
            flight && LANDED_REGEX.containsMatchIn(compact) -> TripStatus.LANDED
            flight && TAKEOFF_REGEX.containsMatchIn(compact) -> TripStatus.TAKEOFF
            flight && BOARDING_REGEX.containsMatchIn(compact) -> TripStatus.BOARDING
            flight && SECURITY_REGEX.containsMatchIn(compact) -> TripStatus.SECURITY
            flight && (CHECKIN_REGEX.containsMatchIn(compact) || counter.isNotBlank()) -> TripStatus.CHECKIN
            !flight && CHECKING_REGEX.containsMatchIn(compact) -> TripStatus.CHECKING
            !flight && DEPARTED_REGEX.containsMatchIn(compact) -> TripStatus.DEPARTED
            delay > 0 || (hasDelayWord && !ON_TIME_REGEX.containsMatchIn(compact)) -> TripStatus.DELAYED
            WAITING_REGEX.containsMatchIn(compact) -> TripStatus.WAITING
            else -> TripStatus.UPCOMING
        }
        val expectTime = Regex("""预计\s*(\d{1,2}:\d{2})""").find(compact)?.groupValues?.get(1)
        val note = when {
            expectTime != null -> "预计$expectTime"
            flight && baggage.isNotBlank() -> "行李转盘 $baggage"
            flight && counter.isNotBlank() -> "值机柜台 $counter"
            delay > 0 -> "晚点约${delay}分"
            else -> ""
        }
        return Parsed(status, gate, if (delay > 0) delay else 0, note)
    }

    /** 会议状态解析 */
    private fun parseMeetingState(compact: String): Parsed {
        val status = when {
            MEETING_END_REGEX.containsMatchIn(compact) -> TripStatus.MEETING_END
            MEETING_ON_REGEX.containsMatchIn(compact) -> TripStatus.MEETING_ON
            MEETING_SOON_REGEX.containsMatchIn(compact) -> TripStatus.MEETING_SOON
            else -> TripStatus.UPCOMING
        }
        // 平台：gate 复用为「腾讯会议 / 企业微信」
        val platform = when {
            compact.contains("腾讯会议") || compact.contains("meeting.tencent", true) -> "腾讯会议"
            compact.contains("企业微信") || compact.contains("企微") -> "企业微信会议"
            compact.contains("钉钉") -> "钉钉会议"
            else -> ""
        }
        return Parsed(status, platform, 0, "")
    }

    /** 快递状态解析 */
    private fun parseExpressState(compact: String): Parsed {
        val status = when {
            EXP_DELIVERED_REGEX.containsMatchIn(compact) -> TripStatus.EXPRESS_DELIVERED
            EXP_DELIVERING_REGEX.containsMatchIn(compact) -> TripStatus.EXPRESS_DELIVERING
            EXP_TRANSIT_REGEX.containsMatchIn(compact) -> TripStatus.EXPRESS_TRANSIT
            else -> TripStatus.UPCOMING
        }
        val pickup = PICKUP_CODE_REGEX.find(compact)?.groupValues?.get(1)?.uppercase().orEmpty()
        return Parsed(status, pickup, 0, "")
    }

    private data class Parsed(
        val status: TripStatus,
        val gate: String,
        val delay: Int,
        val note: String,
    )

    /**
     * 从整段文字解析「完整事件」（号 + 时间 + 地点）。
     * 交通/会议能解析出时间，快递一般不解析完整事件（靠通知即时触发）。
     */
    fun parseFullTrip(text: String, source: String): Trip? {
        val compact = text.replace(Regex("\\s+"), " ")
        val code = findCode(compact) ?: return null
        if (code.kind == TripKind.EXPRESS) return null // 快递不走闹钟行程

        val timeM = TIME_REGEX.find(compact) ?: return null
        val hour = (timeM.groupValues[1].ifBlank { timeM.groupValues[3] }).toIntOrNull() ?: return null
        val minute = (timeM.groupValues[2].ifBlank { timeM.groupValues[4] }).toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null

        val cal = Calendar.getInstance()
        val dateM = DATE_REGEX.find(compact)
        if (dateM != null) {
            val month = dateM.groupValues[1].toIntOrNull()
            val day = dateM.groupValues[2].toIntOrNull()
            if (month != null && day != null && month in 1..12 && day in 1..31) {
                cal.set(Calendar.MONTH, month - 1)
                cal.set(Calendar.DAY_OF_MONTH, day)
            }
        } else if (compact.contains("明天") || compact.contains("明日")) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (dateM == null && !compact.contains("明天") && !compact.contains("明日")
            && cal.timeInMillis < System.currentTimeMillis()
        ) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        val departAt = cal.timeInMillis

        val stationM = STATION_PAIR_REGEX.find(compact)
        val from = stationM?.groupValues?.get(1)?.trim().orEmpty()
        val to = stationM?.groupValues?.get(2)?.trim().orEmpty()
        val seat = SEAT_REGEX.find(compact)?.groupValues?.get(1)?.trim().orEmpty()
        val gate = if (code.kind == TripKind.MEETING) {
            when {
                compact.contains("腾讯会议") || compact.contains("meeting.tencent", true) -> "腾讯会议"
                compact.contains("企业微信") || compact.contains("企微") -> "企业微信会议"
                else -> ""
            }
        } else {
            GATE_REGEX.find(compact)?.let {
                (it.groupValues[1].takeIf { s -> s.isNotBlank() } ?: it.groupValues[2]).uppercase()
            }.orEmpty()
        }

        val syntheticId = -(code.no + departAt).hashCode().toLong()
        Log.d(TAG, "抓拍完整事件 [${code.kind}][$source]: ${code.no} @$departAt")
        return Trip(
            eventId = syntheticId,
            trainNo = code.no,
            fromStation = from.ifEmpty { if (code.kind == TripKind.MEETING) "会议" else "出发地" },
            toStation = to.ifEmpty { if (code.kind == TripKind.MEETING) "" else "到达地" },
            departAt = departAt,
            arriveAt = 0L,
            seat = seat,
            gate = gate,
            rawTitle = compact.take(120),
            kind = code.kind,
        )
    }
}
