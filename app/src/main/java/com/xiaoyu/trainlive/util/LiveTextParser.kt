package com.xiaoyu.trainlive.util

import android.util.Log
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripStatus
import java.util.Calendar

/**
 * 从「屏幕文字」或「通知文字」中解析实况动态 / 完整事件。
 *
 * 一套解析器按号段格式自动分流两类场景：
 *   - 火车：G/D/C/Z/T/S/K + 数字（G1234）
 *   - 航班：2 位航司代码 + 数字（CA1234 / MU5678）
 *
 * 全部本地正则，不调 AI、零 Key —— 解析过程一次网络请求都没有。
 * （App 唯一的联网是到达时刻缺失时去 12306 查一次时刻表，与这里的解析无关。）
 */
object LiveTextParser {

    private const val TAG = "LiveTextParser"

    /** 永不匹配，正则编译失败时降级用（兼容性兜底，见 TripParser.rx） */
    private val NEVER_MATCH = Regex("\u0000neverseen\u0000")

    /** 编译正则并兜底：某条模式在个别 ROM 上不兼容时只让该规则失效，不让类初始化崩掉 */
    private fun rx(pattern: String, vararg options: RegexOption): Regex = try {
        Regex(pattern, if (options.isEmpty()) emptySet() else options.toSet())
    } catch (t: Throwable) {
        Log.e(TAG, "正则编译失败，已降级为不匹配：$pattern", t)
        NEVER_MATCH
    }

    // —— 交通 ——
    private val TRAIN_NO_REGEX = rx("""\b([GDCZTSK][0-9]{1,4})\b""", RegexOption.IGNORE_CASE)
    private val FLIGHT_NO_REGEX = rx("""\b([A-Z]{2}[0-9]{2,4})\b""", RegexOption.IGNORE_CASE)

    // —— 状态 ——
    private val GATE_REGEX = rx(
        """(?:检票口[号]?|登机口|登机门)(?::|：)?\s*([A-Za-z0-9]{1,5})|([A-Za-z0-9]{1,5})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )
    private val COUNTER_REGEX = rx("""(?:值机柜台|柜台)(?::|：)?\s*([A-Za-z0-9]{1,6})""")
    private val BAGGAGE_REGEX = rx("""(?:行李转盘|转盘)(?::|：)?\s*([A-Za-z0-9]{1,4})""")
    private val DELAY_REGEX = rx("""(?:晚点|延误|推迟)\s*约?\s*([0-9]{1,3})\s*(?:分|分钟)""")
    private val ON_TIME_REGEX = rx("""(?:正点|准点|正点起飞|正点发车)""")
    private val CHECKING_REGEX = rx("""开始检票|正在检票|检票中|已开始检票|即将检票|检票口已开""")
    private val BOARDING_REGEX = rx("""开始登机|正在登机|登机中|即将登机|可以登机|登机口已开""")
    private val CHECKIN_REGEX = rx("""值机中|开放值机|值机柜台|开始值机|可以值机""")
    private val SECURITY_REGEX = rx("""已过安检|通过安检|安检完成""")
    private val TAKEOFF_REGEX = rx("""已起飞|已经起飞|起飞了|航班起飞""")
    private val LANDED_REGEX = rx("""已落地|已经落地|航班到达|已到达""")
    private val BAGGAGE_STATUS_REGEX = rx("""行李转盘|行李提取|取行李""")
    private val CANCELLED_REGEX = rx("""航班取消|列车停运|已取消|取消航班|取消乘车|车次停运""")
    private val DEPARTED_REGEX = rx("""已发车|列车已开|已开车|停止检票|已出站""")
    private val WAITING_REGEX = rx("""候车|待检票|正在候车|候机|正在候机""")

    // —— 时间/地点/座位解析 ——
    private val STATION_PAIR_REGEX = rx(
        """([\u4e00-\u9fa5]{2,8})(?:站|机场)?\s*(?:→|->|—|－|至|到|发往|开往|飞往)\s*([\u4e00-\u9fa5]{2,8})(?:站|机场)?"""
    )
    private val TIME_REGEX = rx("""([0-9]{1,2})(?::|：)([0-9]{2})|([0-9]{1,2})点([0-9]{2})分?""")
    private val DATE_REGEX = rx("""([0-9]{1,2})[月/-]([0-9]{1,2})[日]?""")
    private val SEAT_REGEX = rx(
        """([0-9]{1,2}\s*车\s*[0-9]{1,3}\s*[A-F]?\s*号?|[0-9]{1,3}\s*[A-F]\s*座|座位(?:号)?(?::|：)?\s*[^\s,，;；]{2,12})""",
        RegexOption.IGNORE_CASE,
    )

    /** 识别到的号 + 场景：交通两类 */
    private data class Code(val no: String, val kind: TripKind)

    private fun findCode(compact: String): Code? {
        TRAIN_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()?.let { return Code(it, TripKind.TRAIN) }
        FLIGHT_NO_REGEX.find(compact)?.groupValues?.get(1)?.uppercase()?.let { return Code(it, TripKind.FLIGHT) }
        return null
    }

    private fun isFlight(code: String) = FLIGHT_NO_REGEX.matches(code)

    /**
     * 解析动态状态：屏幕/通知文字 → 结构化状态。
     * @return 连票号都抓不到返回 null
     */
    fun parse(text: String, source: String): TripLiveState? {
        if (text.isBlank()) return null
        val compact = text.replace(Regex("\\s+"), " ")

        val code = findCode(compact) ?: run {
            Log.d(TAG, "未识别票号，跳过: ${compact.take(60)}")
            return null
        }

        val (status, gate, seat, delay, note) = parseTransport(compact, code)

        Log.d(TAG, "解析成功 [${code.kind}][$source]: ${code.no} status=$status gate=$gate seat=$seat")
        return TripLiveState(
            trainNo = code.no,
            gate = gate,
            seat = seat,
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
        val seat = extractSeat(compact)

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
        val expectTime = rx("""预计\s*([0-9]{1,2}:[0-9]{2})""").find(compact)?.groupValues?.get(1)
        val note = when {
            expectTime != null -> "预计$expectTime"
            flight && baggage.isNotBlank() -> "行李转盘 $baggage"
            flight && counter.isNotBlank() -> "值机柜台 $counter"
            delay > 0 -> "晚点约${delay}分"
            else -> ""
        }
        return Parsed(status, gate, seat, if (delay > 0) delay else 0, note)
    }

    private data class Parsed(
        val status: TripStatus,
        val gate: String,
        val seat: String,
        val delay: Int,
        val note: String,
    )

    /** 座位号提取：先按「座位:」定位，再按车+座格式全局找 */
    private fun extractSeat(compact: String): String {
        val labeled = rx("""座位(?:号)?(?::|：)?\s*([^\s,，;；]{2,12})""")
            .find(compact)?.groupValues?.get(1)
        return (labeled?.takeIf { SEAT_REGEX.containsMatchIn(it) }
            ?: SEAT_REGEX.find(compact)?.groupValues?.get(1))?.trim().orEmpty()
    }

    /**
     * 从整段文字解析「完整事件」（号 + 时间 + 地点 + 座位）。
     */
    fun parseFullTrip(text: String, source: String): Trip? {
        val compact = text.replace(Regex("\\s+"), " ")
        val code = findCode(compact) ?: return null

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
        val seat = extractSeat(compact)
        val gate = GATE_REGEX.find(compact)?.let {
            (it.groupValues[1].takeIf { s -> s.isNotBlank() } ?: it.groupValues[2]).uppercase()
        }.orEmpty()

        val syntheticId = -(code.no + departAt).hashCode().toLong()
        Log.d(TAG, "抓拍完整事件 [${code.kind}][$source]: ${code.no} @$departAt seat=$seat")
        return Trip(
            eventId = syntheticId,
            trainNo = code.no,
            // 抓拍常常读不到站名（页面上只有「出发地」这类标签），留空即可，
            // 交给日历那份补；填占位词反而会盖掉真实站名
            fromStation = from,
            toStation = to,
            departAt = departAt,
            arriveAt = 0L,
            seat = seat,
            gate = gate,
            rawTitle = compact.take(120),
            kind = code.kind,
        )
    }
}
