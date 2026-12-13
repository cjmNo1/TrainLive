package com.xiaoyu.trainlive.data

import android.content.ContentResolver
import android.content.Context
import android.provider.CalendarContract
import android.util.Log
import com.xiaoyu.trainlive.util.TripParser

/**
 * 从系统日历读取 12306 / 智行行程。
 *
 * 「添加到日历」会把车次、时间、检票口等写入系统日历（部分渠道还会把座位号
 * 写进扩展属性 ExtendedProperties），我们只读查询，不修改、不依赖私有接口。
 */
class CalendarRepository(private val context: Context) {

    private val resolver: ContentResolver = context.contentResolver

    /** 日历原始事件（未解析），用于诊断「日历里到底写了什么」 */
    data class RawEvent(
        val id: Long,
        val title: String,
        val description: String,
        val location: String,
        val extra: String,
        val begin: Long,
        val end: Long,
    )

    companion object {
        private const val TAG = "CalendarRepository"

        private val PROJECTION = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DESCRIPTION,
            CalendarContract.Events.EVENT_LOCATION,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.ALL_DAY,
        )
        private const val IDX_ID = 0
        private const val IDX_TITLE = 1
        private const val IDX_DESC = 2
        private const val IDX_LOCATION = 3
        private const val IDX_BEGIN = 4
        private const val IDX_END = 5
        private const val IDX_ALL_DAY = 6

        /**
         * 扫描窗口：过去 1 天 ~ 未来 30 天。
         *
         * 早先只扫未来 3 天，结果「过几天才演」的演出票压根读不进来 —— 用户
         * 在日历里加了大麦演出，App 却说没识别到。日历查询本身很便宜，放宽
         * 到 30 天足以覆盖绝大多数提前购票的场景，闹钟只在临近窗口才真正排。
         */
        private const val DAY = 24 * 60 * 60 * 1000L
        private const val FUTURE_DAYS = 30L
    }

    /** 读取窗口内的原始日历事件（不做车次识别），供诊断与解析复用 */
    fun loadRawEvents(): List<RawEvent> {
        val now = System.currentTimeMillis()
        val selection =
            "(${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?)"
        val args = arrayOf((now - DAY).toString(), (now + FUTURE_DAYS * DAY).toString())
        val sort = "${CalendarContract.Events.DTSTART} ASC"

        val events = mutableListOf<RawEvent>()
        val cursor = try {
            resolver.query(CalendarContract.Events.CONTENT_URI, PROJECTION, selection, args, sort)
        } catch (e: Throwable) {
            Log.w(TAG, "查询日历失败: ${e.message}")
            null
        } ?: return emptyList()

        cursor.use { c ->
            while (c.moveToNext()) {
                // 全天事件（生日、节假日）不可能是车次，跳过
                if (c.getInt(IDX_ALL_DAY) == 1) continue
                val id = c.getLong(IDX_ID)
                events.add(
                    RawEvent(
                        id = id,
                        title = c.getString(IDX_TITLE).orEmpty(),
                        description = c.getString(IDX_DESC).orEmpty(),
                        location = c.getString(IDX_LOCATION).orEmpty(),
                        extra = loadExtendedText(id),
                        begin = c.getLong(IDX_BEGIN),
                        end = c.getLong(IDX_END),
                    ),
                )
            }
        }
        return events
    }

    /** 读取事件扩展属性（有些订票渠道把「座位号」放在这里） */
    private fun loadExtendedText(eventId: Long): String {
        return try {
            resolver.query(
                CalendarContract.ExtendedProperties.CONTENT_URI,
                arrayOf(CalendarContract.ExtendedProperties.VALUE),
                "${CalendarContract.ExtendedProperties.EVENT_ID} = ?",
                arrayOf(eventId.toString()),
                null,
            )?.use { c ->
                buildString {
                    while (c.moveToNext()) {
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let {
                            if (isNotEmpty()) append(' ')
                            append(it)
                        }
                    }
                }
            }.orEmpty()
        } catch (e: Throwable) {
            ""
        }
    }

    /**
     * 查询所有可识别的行程，按发车时间升序。
     * 需要 READ_CALENDAR 权限（调用方负责申请）。
     */
    fun loadUpcomingTrips(): List<Trip> =
        loadRawEvents().mapNotNull { e ->
            TripParser.parse(
                eventId = e.id,
                title = e.title,
                description = e.description,
                location = e.location,
                begin = e.begin,
                end = e.end,
                extra = e.extra,
            )
        }

    /** 找到当前应该展示胶囊的那趟行程（发车前 2h ~ 到达后 30min） */
    fun findActiveTrip(now: Long = System.currentTimeMillis()): Trip? =
        loadUpcomingTrips().firstOrNull { it.isActive(now) }
}
