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

    /** 解析完整行程时，车次前后各取多少字当上下文（日期在前、时刻/站名在后；太长会串到别的车次） */
    private const val CONTEXT_BEFORE = 72
    private const val CONTEXT_AFTER = 220

    /** 判状态时车次前后各取多少字（比行程上下文宽些，通知里状态词常隔得远；但别把整页新闻带进来） */
    private const val STATUS_BEFORE = 160
    private const val STATUS_AFTER = 260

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
    //
    // 边界不用 \b：JVM 的 \b 把汉字也算作单词字符，
    // "…的N398次列车" / "G2561次" 这种中文紧贴车次的写法 \b 根本匹配不上。
    // 改成「前后不是字母数字」的显式边界，中文紧邻也能认。
    // 前缀补齐 N（管内临客）/ L（临客）/ Y（旅游列车）/ A（按需）—— 深圳的城际、临客大量用这几个字头。
    // 2.4.6 按 2026 版《列车车次编排规定》补上 V / X：11-25 起原 T→N、原 K / 无字头数字→V
    // （如呼和浩特-包头 V691），12-28 起新增 X 字头；通知/识屏里漏掉 V 会导致动态状态也认不出。
    private val TRAIN_NO_REGEX =
        rx("""(?<![A-Za-z0-9])([GDCZTSKYNLAVX][0-9]{1,4})(?![0-9])""", RegexOption.IGNORE_CASE)
    private val FLIGHT_NO_REGEX =
        rx("""(?<![A-Za-z0-9])([A-Z]{2}[0-9]{2,4})(?![0-9])""", RegexOption.IGNORE_CASE)

    /** 无字头车次（1461 / 6061 这类普快）：四位纯数字，年份 19xx / 20xx 由 findCode 里排除 */
    private val TRAIN_PURE_NUM_REGEX = rx("""(?<![0-9])([1-9][0-9]{3})(?![0-9])""")

    /** 航班语境词：出现这些词时，「MU5108 … 登机口 C12」里的 C12 不该抢走车次位 */
    private val FLIGHT_CONTEXT_REGEX =
        rx("""航班|登机口|登机门|值机|行李转盘|起飞|落地|航站楼|机票|乘机""")

    // —— 状态 ——
    // 检票口/登机口：先认「登机口 C12」这种前缀式，再认「C12 登机口」后缀式。
    // 后缀式必须排除紧跟在时间后面的数字 —— "08:30 登机口 C12" 里的 30 会被当成登机口
    private val GATE_LABEL_REGEX = rx(
        """(?:检票口|登机口|登机门)[号]?\s*(?::|：)?\s*([A-Za-z0-9]{1,5})""",
        RegexOption.IGNORE_CASE,
    )
    /** 带冒号的检票口可以是中文（12306 的「检票口: 一层1号检票口」）；必须带冒号，避免「检票口已开」被吞成检票口 */
    private val GATE_COLON_REGEX = rx(
        """(?:检票口|登机口|登机门)\s*(?::|：)\s*([\u4e00-\u9fa5A-Za-z0-9]{1,10})""",
        RegexOption.IGNORE_CASE,
    )
    private val GATE_SUFFIX_REGEX = rx(
        """(?<![0-9:：])([A-Za-z0-9]{1,5})\s*(?:检票口|登机口)""",
        RegexOption.IGNORE_CASE,
    )
    /**
     * 智行「行程提醒」中文检票口：「检票口一层候车室12号口」「检票口一层1号检票口」。
     * 跳过「一层/候车室」这类占位中文，抓紧邻「号口 / 号检票口 / 检票口」的数字。
     */
    private val GATE_ZH_REGEX = rx(
        """(?:检票口|登机口|登机门)[^0-9A-Za-z]{0,8}([0-9]{1,3})\s*号\s*(?:检票口|登机口|口)""",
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

    /**
     * 12306 首页「本人行程」卡片：`08:22从包头12:04到达北京北历时 历时3小时42分`
     * —— 出发/到达站夹在时刻之间、带「从」「到达」两个字，STATION_PAIR_REGEX 抓不到。
     */
    private val STATION_HOME_REGEX = rx(
        """从([\u4e00-\u9fa5]{2,8})\s*[0-9]{1,2}[:：][0-9]{2}\s*到达\s*([\u4e00-\u9fa5]{2,8}?)(?=历时|乘车|检票|座位|点击|计划|[\s,，。;；]|$)"""
    )

    /**
     * 12306「本人车票」卡片布局：`07:30 N398 08:09 深圳 12月27日(周日) 东莞东`
     * —— 出发站与到达站之间夹着日期，没有任何箭头或「到」字，
     * STATION_PAIR_REGEX 抓不到，单独补一条「站名 日期 站名」的形态。
     */
    private val STATION_CARD_REGEX = rx(
        """([\u4e00-\u9fa5]{2,8})\s*[0-9]{1,2}月[0-9]{1,2}日(?:[（(][^)）]*[)）])?\s*([\u4e00-\u9fa5]{2,8})"""
    )
    private val TIME_REGEX = rx("""([0-9]{1,2})(?::|：)([0-9]{2})|([0-9]{1,2})点([0-9]{2})分?""")
    private val DATE_REGEX = rx("""([0-9]{1,2})[月/-]([0-9]{1,2})[日]?""")
    private val SEAT_REGEX = rx(
        """([0-9]{1,2}\s*车(?:厢)?\s*[0-9]{1,3}\s*[A-F]?\s*号?|[0-9]{1,3}\s*[A-F]\s*座|座位(?:号)?(?::|：)?\s*[^\s,，;；]{2,12})""",
        RegexOption.IGNORE_CASE,
    )

    /** 座位号简写（航班常见）：32A / 12C —— 没有「车」「座」这些字，单独认 */
    private val SEAT_PLAIN_REGEX = rx("""[0-9]{1,3}\s*[A-Fa-f]""")

    /** 识别到的号 + 场景：交通两类。index 是它在整段文字里的位置，供按车次局部取上下文 */
    private data class Code(val no: String, val kind: TripKind, val index: Int = 0)

    private fun findCode(compact: String): Code? {
        val trainM = TRAIN_NO_REGEX.find(compact)
        val flightM = FLIGHT_NO_REGEX.find(compact)
        val train = trainM?.groupValues?.get(1)?.uppercase()
        val flight = flightM?.groupValues?.get(1)?.uppercase()
        // 车次是「单字母+数字」，航班是「两字母+数字」，但登机口号也长成 C12 那样。
        // 文案里有航班语境时优先认航班号，否则 "MU5108 … 登机口 C12" 会被当成 C12 次列车。
        if (flight != null && (train == null || FLIGHT_CONTEXT_REGEX.containsMatchIn(compact))) {
            return Code(flight, TripKind.FLIGHT, flightM?.range?.first ?: 0)
        }
        if (train != null) return Code(train, TripKind.TRAIN, trainM?.range?.first ?: 0)
        // 纯数字车次放最后：航班的「MU5108」里含 5108，先给带字母的规则机会
        TRAIN_PURE_NUM_REGEX.findAll(compact).firstOrNull {
            val v = it.groupValues[1]
            !v.startsWith("19") && !v.startsWith("20")
        }?.let {
            Log.d(TAG, "按纯数字车次识别：${it.groupValues[1]}")
            return Code(it.groupValues[1], TripKind.TRAIN, it.range.first)
        }
        return null
    }

    private fun isFlight(code: String) = FLIGHT_NO_REGEX.matches(code)

    /** 页面上出现的所有车次/航班号（按出现顺序去重）。列表页会一次列出好几趟，判断是不是列表页用 */
    fun distinctCodes(text: String): List<String> {
        val compact = text.replace(Regex("\\s+"), " ")
        val out = LinkedHashSet<String>()
        TRAIN_NO_REGEX.findAll(compact).forEach { out.add(it.groupValues[1].uppercase()) }
        FLIGHT_NO_REGEX.findAll(compact).forEach { out.add(it.groupValues[1].uppercase()) }
        return out.toList()
    }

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

        // 整页 H5 里满是新闻/广告（「列车晚点」「已取消」），不能整页拿去判状态；
        // 和 parseFullTrip 一样只取车次附近这一段（通知/短信很短，取完仍是全文）
        //
        // 一屏多趟车时，每趟的内容落在「本车次号 → 下一车次号」之间：
        // 不截断会把隔壁趟的「检票口一层候车室12号口」扫进来，串到当前车次上
        // （K6732 就被串成 G793 的 12 号口）。左界就取本车次号，右界截到下一车次号，
        // 窗口只含当前这一趟的上下文；单趟车（通知/短信）仍保留原前后窗口，
        // 以兼容「检票口 A12，G793 开始检票」这类检票口写在车次前的句式。
        val allCodes = TRAIN_NO_REGEX.findAll(compact).toList()
        val curIdx = allCodes.indexOfFirst { it.range.first == code.index }
        val multi = allCodes.size > 1 && curIdx >= 0
        val rightBound = if (curIdx >= 0 && curIdx < allCodes.lastIndex)
            allCodes[curIdx + 1].range.first else compact.length
        val winStart = if (multi) code.index else (code.index - STATUS_BEFORE).coerceAtLeast(0)
        val winEnd = minOf(code.index + STATUS_AFTER, rightBound, compact.length)
        val seg = compact.substring(winStart, winEnd)

        val (status, gate, seat, delay, note) = parseTransport(seg, code)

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
        val gate = findGate(compact)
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

    /** 占位文案：12306 没放检票口时写「检票口: 暂无检票口信息」，不能当检票口 */
    private val GATE_PLACEHOLDER_REGEX = rx("""暂无|未公布|未分配|待定|未知|候定|^无$""")

    /**
     * 检票口 / 登机口：带冒号的最优先（可为中文名），再认中文楼层描述
     * （「检票口一层1号检票口」——必须早于宽松的 [GATE_LABEL_REGEX]，否则会抓到
     * 句尾「检票口」后面紧跟的座位数字「05」），最后才是前缀英文数字与后缀式。
     */
    private fun findGate(compact: String): String =
        (GATE_COLON_REGEX.find(compact)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: GATE_ZH_REGEX.find(compact)?.groupValues?.get(1)
            ?: GATE_LABEL_REGEX.find(compact)?.groupValues?.get(1)
            ?: GATE_SUFFIX_REGEX.find(compact)?.groupValues?.get(1))
            ?.trim()
            ?.takeUnless { GATE_PLACEHOLDER_REGEX.containsMatchIn(it) }
            ?.uppercase().orEmpty()

    /** 座位号提取：先按「座位:」定位，再按车+座格式全局找 */
    private fun extractSeat(compact: String): String {
        val labeled = rx("""座位(?:号)?(?::|：)?\s*([^\s,，;；]{2,12})""")
            .find(compact)?.groupValues?.get(1)
        return (labeled?.takeIf { SEAT_REGEX.containsMatchIn(it) || SEAT_PLAIN_REGEX.matches(it.trim()) }
            ?: SEAT_REGEX.find(compact)?.groupValues?.get(1))?.trim().orEmpty()
    }

    /** 站名清洗：长句里站名常粘着介词（「您购买的从深圳」）或句尾的「的」（「东莞东的」） */
    private fun cleanStation(raw: String): String {
        var s = raw.trim()
        val cut = s.lastIndexOfAny(charArrayOf('从', '自', '由'))
        if (cut in 0 until s.lastIndex - 1) s = s.substring(cut + 1)
        return s.removeSuffix("的").removeSuffix("站").removeSuffix("历时").trim()
    }

    /**
     * 从整段文字解析「完整事件」（号 + 时间 + 地点 + 座位）。
     */
    fun parseFullTrip(text: String, source: String): Trip? {
        val compact = text.replace(Regex("\\s+"), " ")
        val code = findCode(compact) ?: return null

        // 只取车次前后这一段来解析，不能整页取：
        // 12306 首页查询区有「出发日期 12月14日」，本人车票列表里还有一堆旧票，
        // 直接对整页 find 日期/站名会抓到别的上下文（实测把 12 月 19 日的车算成了今天）。
        val winStart = (code.index - CONTEXT_BEFORE).coerceAtLeast(0)
        val winEnd = (code.index + CONTEXT_AFTER).coerceAtMost(compact.length)
        val seg = compact.substring(winStart, winEnd)
        val codePos = code.index - winStart

        val timeM = TIME_REGEX.find(seg) ?: return null
        val hour = (timeM.groupValues[1].ifBlank { timeM.groupValues[3] }).toIntOrNull() ?: return null
        val minute = (timeM.groupValues[2].ifBlank { timeM.groupValues[4] }).toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null

        // 日期取离车次最近的那个：首页卡片日期在车次后（…12月19日周六08:22），
        // 本人车票/订单页日期在车次前（乘车日期：2026年12月19日 周六 G2482车次）
        val cal = Calendar.getInstance()
        val dateM = DATE_REGEX.findAll(seg).minByOrNull { m ->
            when {
                m.range.last < codePos -> codePos - m.range.last
                m.range.first > codePos -> m.range.first - codePos
                else -> 0
            }
        }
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

        // 首页「从包头12:04到达北京北」放最前：它最具体，且能避免被页面别处的「X 到 Y」抢走
        val stationM = STATION_HOME_REGEX.find(seg)
            ?: STATION_PAIR_REGEX.find(seg)
            ?: STATION_CARD_REGEX.find(seg)
        val from = cleanStation(stationM?.groupValues?.get(1).orEmpty())
        val to = cleanStation(stationM?.groupValues?.get(2).orEmpty())
        val seat = extractSeat(seg)
        val gate = findGate(seg)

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
