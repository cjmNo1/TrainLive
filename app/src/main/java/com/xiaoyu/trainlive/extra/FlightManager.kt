package com.xiaoyu.trainlive.extra

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import com.xiaoyu.trainlive.data.CalendarRepository
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.Trip
import com.xiaoyu.trainlive.data.TripKind
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStatus
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.diag.Diag
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.scheduler.TripMonitorService
import java.util.Calendar
import kotlin.math.abs

/**
 * 航旅纵横航班动态 → 并入 TrainLive 原有的「机票 / 航班」行程体系。
 *
 * 以前这里自己发一张独立的实况卡（通知 id 3011），和日历/抓拍出来的航班行程
 * 是两套东西：同一趟飞机可能同时挂两张卡，状态还各说各的。
 * 现在只做一件事：把航旅纵横通知里抠出的结构化信息写进 [TripStore] 的动态状态
 * （登机口、登机时间、值机柜台、延误、状态），并触发原有的 [TripMonitorService] 刷新；
 * 如果本地还没有这趟航班的行程，就自动抓拍成一张机票行程。
 *
 * 完全依赖航旅纵横的通知文案（通知使用权），不联网、不上传、不模拟点击。
 */
object FlightManager {
    private const val TAG = "FlightLive"
    const val PKG = "com.umetrip.android.msky.app"

    // 结束 / 取消 / 行李
    private val CANCELLED = Regex("航班取消|航班已取消|取消航班|已取消")
    private val LANDED = Regex("已到达|已落地|航班到达|已抵达|到达目的地|已降落|航班降落")
    private val BAGGAGE = Regex("行李转盘|行李提取|取行李")
    // 行李转盘号：行李转盘 5 / 行李转盘5号 / 行李转盘为9号 / 行李提取 12 号
    private val BAGGAGE_NO = Regex(
        "(?:行李转盘|行李提取|取行李)(?:号)?\\s*(?:为|是|在|位于|变更为|变更至|调整为)?\\s*[:：]?\\s*([A-Za-z]?\\d{1,3})",
    )
    // 状态关键词（从最需要突出到最普通）
    // 含真实催促登机推送的语序：「即将结束登机，请立刻前往22号登机口」
    private val BOARDING = Regex(
        "开始登机|正在登机|登机中|请登机|尽快登机|催促登机|立即登机|最后召集|开始检票|正在检票|" +
            "即将结束登机|结束登机|已登机|请立刻前往|请尽快前往|请立即前往|登机口即将关闭",
    )
    private val TAKEN_OFF = Regex("已起飞|航班起飞|已经起飞|舱门关闭|已推出|实际起飞")
    private val DELAY = Regex("延误|晚点|推迟|预计晚于|起飞时间变更")
    private val CHECKIN = Regex("值机开放|开放值机|可以值机|开始值机|值机已开放|办理值机|网上值机|已值机|值机成功|已完成值机")
    private val WAITING = Regex("候机|等待登机|待登机")
    private val CHANGE = Regex(
        "登机口变更|登机口调整|更改登机口|登机口由.{1,6}(?:变更|更改|改|调整)|" +
            "登机口.{0,6}(?:变更为|更改为|更换为|改为|调整至|调整到|变更至|改至)",
    )

    // 航班号：两位航司代码 + 3~4 位数字（MU5101 / CA1234）；先转大写再匹配
    private val FLIGHT_NO = Regex("(?<![A-Z0-9])([A-Z]{2}\\d{3,4})(?![A-Z0-9])")
    // 登机口：
    //  1) 变更后的新登机口（「登机口由25号变更为32号」）→ 只在确认是登机口变更时才用，避免误抓时间
    //  2) 关键词在前的「登机口 C12 / Gate C12」
    //  3) 真实推送常见的关键词在后「前往22号登机口 / 25号登机口」
    private val GATE_NEW = Regex(
        "(?:变更为|更改为|更换为|改为|调整至|调整到|变更至|改至|更新为)\\s*([A-Za-z]{0,2}\\d{1,3}[A-Za-z]?)\\s*号?(?![0-9:：])",
    )
    private val GATE = Regex(
        "(?:登机口|登机门|Gate)\\s*[:：]?\\s*([A-Za-z]{0,2}\\d{1,3}[A-Za-z]?)(?![0-9:：])",
        RegexOption.IGNORE_CASE,
    )
    private val GATE_PRE = Regex("([A-Za-z]{0,2}\\d{1,3}[A-Za-z]?)\\s*号?\\s*(?:登机口|登机门|闸口)")
    // 值机柜台：F01 或 F01-F12
    private val COUNTER = Regex(
        "(?:值机柜台|办理值机|值机岛|柜台)(?:号)?\\s*(?:为|是)?\\s*[:：]?\\s*([A-Za-z0-9]{1,3}(?:\\s*[-~—至]\\s*[A-Za-z0-9]{1,3})?)",
    )
    private val BOARD_TIME = Regex(
        "(?:登机时间|开始登机时间|登机开始)(?:为|是|调整为|变更至|提前至)?\\s*[:：]?\\s*([01]?\\d|2[0-3])[:：]([0-5]\\d)",
    )
    private val BOARD_TIME2 = Regex("([01]?\\d|2[0-3])[:：]([0-5]\\d)\\s*(?:开始登机|登机)")
    private val DEPART_TIME = Regex(
        "(?:起飞时间|预计起飞时间|计划起飞时间|预计起飞|计划起飞|起飞|延误至|延误到|推迟至|推迟到)" +
            "(?:为|是|调整为|变更为|提前至|推迟至|延至)?\\s*[:：]?\\s*([01]?\\d|2[0-3])[:：]([0-5]\\d)",
    )
    private val DEPART_TIME2 = Regex("([01]?\\d|2[0-3])[:：]([0-5]\\d)\\s*起飞")
    // 到达时间：方案 G 卡片要算飞行时长，通知里带了就解析出来
    private val ARRIVE_TIME = Regex(
        "(?:到达时间|预计到达时间|计划到达时间|预计到达|计划到达|落地时间|到达|落地)" +
            "(?:为|是|调整为|变更为|提前至|推迟至|延至)?\\s*[:：]?\\s*([01]?\\d|2[0-3])[:：]([0-5]\\d)",
    )
    private val ARRIVE_TIME2 = Regex("([01]?\\d|2[0-3])[:：]([0-5]\\d)\\s*(?:到达|落地)")
    private val DELAY_MIN = Regex("(?:延误|晚点|推迟)\\s*约?\\s*(\\d{1,3})\\s*(?:分|分钟)")
    private val DATE = Regex("(\\d{1,2})月(\\d{1,2})日")
    // 航线：上海虹桥 → 北京首都 / 上海虹桥-北京首都 / 从上海虹桥飞往北京首都
    private val ROUTE = Regex(
        "(?:从)?([\\u4e00-\\u9fa5]{2,8})(?:机场)?\\s*(?:→|->|—|－|-|飞往|到)\\s*([\\u4e00-\\u9fa5]{2,8})(?:机场)?",
    )
    private val ROUTE_STOP = listOf("起飞", "登机", "值机", "航班", "延误", "取消", "到达", "预计", "计划", "机场", "时间", "航站楼")

    fun onNotification(context: Context, sbn: StatusBarNotification) {
        if (sbn.packageName != PKG) return
        val c = context.applicationContext
        // 并入「航班」场景：主场景开关关掉就不处理
        if (!SceneSwitch.isEnabled(TripKind.FLIGHT, c)) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val text = FlymeLive.fullText(n)
        if (text.isBlank()) return
        // 留一份原始文案，便于以后对照真实推送校对解析规则
        Diag.log("航班", "收到通知：${text.replace(Regex("\\s+"), " ").take(180)}")
        handle(c, text)
    }

    private fun handle(c: Context, text: String) {
        val upper = text.uppercase()
        val flightNo = FLIGHT_NO.find(upper)?.groupValues?.get(1).orEmpty()
        val hasGate = GATE.containsMatchIn(text) || GATE_NEW.containsMatchIn(text)
        val looksFlight = flightNo.isNotBlank() || hasGate ||
            BOARDING.containsMatchIn(text) || DELAY.containsMatchIn(text) ||
            CHECKIN.containsMatchIn(text) || LANDED.containsMatchIn(text) ||
            CANCELLED.containsMatchIn(text)
        if (!looksFlight) return
        if (flightNo.isBlank()) {
            Diag.log("航班", "通知里没找到航班号，跳过：${text.take(60)}")
            return
        }

        val gate = ((if (CHANGE.containsMatchIn(text)) GATE_NEW.find(text) else null)
            ?: GATE.find(text) ?: GATE_PRE.find(text))
            ?.groupValues?.get(1)?.uppercase().orEmpty()
        val counter = COUNTER.find(text)?.groupValues?.get(1)
            ?.replace(Regex("\\s+"), "")?.uppercase().orEmpty()
        val baggage = BAGGAGE_NO.find(text)?.groupValues?.get(1)?.uppercase().orEmpty()
        val board = (BOARD_TIME.find(text) ?: BOARD_TIME2.find(text))?.let {
            "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}"
        }.orEmpty()
        val depart = (DEPART_TIME.find(text) ?: DEPART_TIME2.find(text))?.let {
            "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}"
        }.orEmpty()
        val arrive = (ARRIVE_TIME.find(text) ?: ARRIVE_TIME2.find(text))?.let {
            "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}"
        }.orEmpty()
        val date = DATE.find(text)?.value.orEmpty()
        val delayParsed = DELAY_MIN.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        val routeMatch = ROUTE.find(text)
        val from = routeMatch?.groupValues?.get(1).orEmpty()
        val to = routeMatch?.groupValues?.get(2).orEmpty()
        val routeOk = from.isNotBlank() && to.isNotBlank() &&
            ROUTE_STOP.none { from.contains(it) || to.contains(it) } && from != to

        val now = System.currentTimeMillis()
        val noticeDepartAt = if (depart.isNotBlank()) departAt(date, depart, now) else 0L
        // 到达时刻按起飞当天算；若早于/等于起飞（红眼航班跨天）顺延一天
        val noticeArriveAt = if (arrive.isNotBlank() && noticeDepartAt > 0) {
            val a = replaceTime(noticeDepartAt, arrive)
            if (a > noticeDepartAt) a else a + 24 * 3600_000L
        } else 0L

        // 1) 找本地已有的这趟航班行程（日历 + 抓拍）
        var trip = findTrip(c, flightNo, if (noticeDepartAt > 0) noticeDepartAt else now)
        var created = false
        if (trip == null && depart.isNotBlank() && !CANCELLED.containsMatchIn(text) && !LANDED.containsMatchIn(text)) {
            // 本地还没这趟航班：用航旅纵横通知自动抓拍一张机票行程
            val syntheticId = ((flightNo + "@" + noticeDepartAt).hashCode().toLong() and 0x7FFFFFFFL) + 0x20000000L
            val t = Trip(
                eventId = syntheticId,
                trainNo = flightNo,
                fromStation = if (routeOk) from else "",
                toStation = if (routeOk) to else "",
                departAt = noticeDepartAt,
                arriveAt = noticeArriveAt,
                seat = "",
                gate = gate,
                rawTitle = text.take(120),
                kind = TripKind.FLIGHT,
            )
            if (TripPrefs.addCapturedTrip(t, c)) {
                created = true
                TripAlarmScheduler.rescheduleAll(c)
                Diag.log("航班", "自动抓拍机票行程 $flightNo ${t.fromStation}→${t.toStation}")
            }
            trip = t
        }

        // 2) 用通知里的字段补全已有行程的空白项（站名 / 登机口）
        if (trip != null && (routeOk || gate.isNotBlank())) {
            TripPrefs.addCapturedTrip(
                trip.copy(
                    fromStation = if (routeOk && trip.fromStation.isBlank()) from else trip.fromStation,
                    toStation = if (routeOk && trip.toStation.isBlank()) to else trip.toStation,
                    arriveAt = if (noticeArriveAt > 0 && trip.arriveAt <= 0) noticeArriveAt else trip.arriveAt,
                    gate = gate,
                ),
                c,
            )
        }

        // 3) 状态映射；没带状态词的通知（比如只播报登机口变更）保留上一次状态
        val old = TripStore.getLiveState(flightNo, now)
        val explicit: TripStatus? = when {
            CANCELLED.containsMatchIn(text) -> TripStatus.CANCELLED
            BAGGAGE.containsMatchIn(text) -> TripStatus.BAGGAGE
            LANDED.containsMatchIn(text) -> TripStatus.LANDED
            BOARDING.containsMatchIn(text) -> TripStatus.BOARDING
            TAKEN_OFF.containsMatchIn(text) -> TripStatus.TAKEOFF
            DELAY.containsMatchIn(text) -> TripStatus.DELAYED
            CHECKIN.containsMatchIn(text) -> TripStatus.CHECKIN
            WAITING.containsMatchIn(text) -> TripStatus.WAITING
            else -> null
        }
        val status = explicit ?: old?.status ?: TripStatus.UPCOMING

        // 延误分钟数：文案带分钟数优先，否则按「原定起飞 vs 预计起飞」算
        var delayMin = delayParsed
        if (delayMin <= 0 && status == TripStatus.DELAYED && depart.isNotBlank() && trip != null) {
            val newDep = replaceTime(trip.departAt, depart)
            val diff = ((newDep - trip.departAt) / 60_000L).toInt()
            if (diff in 1..720) delayMin = diff
        }

        val note = when {
            status == TripStatus.DELAYED && depart.isNotBlank() ->
                if (delayMin > 0) "延误约${delayMin}分 · 预计$depart 起飞" else "预计$depart 起飞"
            status == TripStatus.DELAYED && delayMin > 0 -> "延误约${delayMin}分"
            CHANGE.containsMatchIn(text) && gate.isNotBlank() -> "登机口已变更为 $gate"
            else -> old?.note.orEmpty()
        }

        // 4) 写进原有动态状态，复用「行程实况」整套渲染与状态机
        TripStore.putLiveState(
            TripLiveState(
                trainNo = flightNo,
                gate = gate,
                seat = "",
                delayMinutes = delayMin,
                status = status,
                note = note,
                source = SOURCE,
                updatedAt = now,
                kind = TripKind.FLIGHT,
                boardingTime = board,
                counter = counter,
                baggage = baggage,
            ),
        )

        // 5) 立刻刷新实况服务（有活跃行程才拉起来）
        val t2 = trip
        val active = t2 != null && t2.isActive(now)
        if (active) {
            runCatching {
                TripMonitorService.start(c)
                TripMonitorService.refresh(c)
            }.onFailure { Log.w(TAG, "刷新航班实况失败: ${it.message}") }
        }

        Diag.log(
            "航班",
            "${status.label} $flightNo 登机口=$gate 登机=$board 起飞=$depart 到达=$arrive 柜台=$counter 转盘=$baggage " +
                "延误=$delayMin 行程=${if (created) "新建" else if (t2 != null) "已有" else "无"}",
        )
        Log.d(TAG, "航班 ${status.label}: ${text.take(100)}")
    }

    private fun findTrip(c: Context, flightNo: String, anchor: Long): Trip? {
        val trips = ArrayList<Trip>()
        if (ContextCompat.checkSelfPermission(c, android.Manifest.permission.READ_CALENDAR)
            == PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { CalendarRepository(c).loadUpcomingTrips() }.getOrNull()?.let(trips::addAll)
        }
        trips.addAll(TripPrefs.loadCapturedTrips(c))
        return trips
            .filter { it.kind == TripKind.FLIGHT && it.trainNo.equals(flightNo, ignoreCase = true) }
            .map { it to abs(it.departAt - anchor) }
            .filter { it.second <= 48 * 3600_000L }
            .minByOrNull { it.second }
            ?.first
    }

    /** 把 M月d日 + HH:mm 拼成时间戳；没有日期按「最近一个还没过去的该时刻」算 */
    private fun departAt(date: String, hhmm: String, now: Long): Long {
        val parts = hhmm.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return 0L
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return 0L
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val dm = DATE.find(date)
        if (dm != null) {
            val mon = dm.groupValues[1].toIntOrNull() ?: 0
            val day = dm.groupValues[2].toIntOrNull() ?: 0
            if (mon in 1..12 && day in 1..31) {
                cal.set(Calendar.MONTH, mon - 1)
                cal.set(Calendar.DAY_OF_MONTH, day)
                return cal.timeInMillis
            }
        }
        // 没写日期：离现在超过 4 小时且已过去，就当作明天的同一班
        if (cal.timeInMillis < now - 4 * 3600_000L) cal.add(Calendar.DAY_OF_MONTH, 1)
        return cal.timeInMillis
    }

    private fun replaceTime(base: Long, hhmm: String): Long {
        val parts = hhmm.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return base
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return base
        return Calendar.getInstance().apply {
            timeInMillis = base
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private const val SOURCE = "umetrip"
}
