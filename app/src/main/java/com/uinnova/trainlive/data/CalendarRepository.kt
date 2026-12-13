package com.uinnova.trainlive.data

import android.content.ContentResolver
import android.content.Context
import android.provider.CalendarContract
import com.uinnova.trainlive.util.TripParser

/**
 * 从系统日历读取 12306 行程。
 *
 * 12306「出行服务 → 添加到日历」会把车次、时间、检票口等写入系统日历，
 * 我们只读查询，不修改、不依赖 12306 私有接口。
 */
class CalendarRepository(private val context: Context) {

    private val resolver: ContentResolver = context.contentResolver

    companion object {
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

        /** 只扫描未来 3 天 ~ 过去 1 天的事件，数据量小、开销低 */
        private const val DAY = 24 * 60 * 60 * 1000L
    }

    /**
     * 查询所有可识别的行程，按发车时间升序。
     * 需要 READ_CALENDAR 权限（调用方负责申请）。
     */
    fun loadUpcomingTrips(): List<Trip> {
        val now = System.currentTimeMillis()
        val selection =
            "(${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?)"
        val args = arrayOf((now - DAY).toString(), (now + 3 * DAY).toString())
        val sort = "${CalendarContract.Events.DTSTART} ASC"

        val trips = mutableListOf<Trip>()
        val cursor = resolver.query(
            CalendarContract.Events.CONTENT_URI,
            PROJECTION,
            selection,
            args,
            sort,
        ) ?: return emptyList()

        cursor.use { c ->
            while (c.moveToNext()) {
                // 全天事件（生日、节假日）不可能是车次，跳过
                if (c.getInt(IDX_ALL_DAY) == 1) continue
                val trip = TripParser.parse(
                    eventId = c.getLong(IDX_ID),
                    title = c.getString(IDX_TITLE),
                    description = c.getString(IDX_DESC),
                    location = c.getString(IDX_LOCATION),
                    begin = c.getLong(IDX_BEGIN),
                    end = c.getLong(IDX_END),
                )
                if (trip != null) trips.add(trip)
            }
        }
        return trips
    }

    /** 找到当前应该展示胶囊的那趟行程（发车前 2h ~ 到达后 30min） */
    fun findActiveTrip(now: Long = System.currentTimeMillis()): Trip? =
        loadUpcomingTrips().firstOrNull { it.isActive(now) }
}
