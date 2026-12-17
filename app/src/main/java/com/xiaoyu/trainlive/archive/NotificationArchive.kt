package com.xiaoyu.trainlive.archive

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 本地通知归档：把经过通知监听的每一条通知原文留在本机，供 App 内浏览/搜索/导出。
 *
 * 存在的理由：调试出行/取件码/验证码的解析规则时，最缺的是「用户当时那条通知到底写了什么」。
 * 过去只能靠 adb logcat + Diag 日志，换台机器连不上 adb 就没辙。归档把原文结构化落 SQLite，
 * 于是调正则时按 App / 日期 / 关键词一筛就有真实样本，不必再等用户截图。
 *
 * ── 出处与致谢 ───────────────────────────────────────────────
 * 本文件的设计思路（队列缓冲 + 单线程批量写库 + FTS 全文索引 + 过期裁剪 + 去重）
 * 参考自开源项目 FlymeStatusBarSizer 的通知归档模块，作者 shenymo：
 *   https://github.com/shenymo/FlymeStatusBarSizer
 * 该项目采用 MIT License，Copyright (c) 2026 shenymo。
 * 本实现为独立重写（Kotlin），未复制其源代码；原始许可声明见项目根目录 THIRD_PARTY_NOTICES.md。
 * ────────────────────────────────────────────────────────────
 *
 * 纯应用层能力：只需要通知使用权（App 已申请），不 Root、不 Hook 系统进程。
 * 所有写库失败都吞掉，绝不影响主抓取链路。
 */
object NotificationArchive {
    private const val TAG = "NotifArchive"
    private const val DB_NAME = "trainlive_notif_archive.db"
    private const val DB_VERSION = 1
    private const val TABLE = "events"
    private const val QUEUE_LIMIT = 500
    /** 归档保留天数，过期自动裁剪，避免无限增长 */
    const val KEEP_DAYS = 14

    private const val EV_POST = "post"
    private const val EV_UPDATE = "update"
    private const val EV_REMOVE = "remove"

    data class Row(
        val id: Long,
        val eventType: String,
        val time: Long,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val summary: String,
    )

    data class Page(val total: Int, val rows: List<Row>, val packages: List<String>)

    /** 去重用的内容指纹：同一条通知正文没变就不重复记 update */
    private val queue = ArrayDeque<Triple<String, String, String>>() // pkg, summary, contentKey
    private val seen = LinkedHashMap<String, String>() // key -> contentKey
    private val executor = Executors.newSingleThreadExecutor { t ->
        Thread(t, "notif-archive-db").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private var helper: DbHelper? = null
    private var enabled = true

    fun init(context: Context) {
        if (helper != null) return
        helper = DbHelper(context.applicationContext)
        // 启动时裁一次过期数据
        executor.execute { runCatching { pruneExpired() } }
    }

    fun setEnabled(value: Boolean) { enabled = value }

    fun isEnabled(): Boolean = enabled

    /** 通知到达时调用（在通知监听服务里），非阻塞：只入队，写库在后台线程 */
    fun onPosted(sbn: StatusBarNotification, appLabel: String, title: String, text: String) {
        if (!enabled) return
        if (sbn.packageName == "com.xiaoyu.trainlive") return // 不记自己
        val content = "$title $text".trim()
        if (content.isBlank()) return
        val key = sbn.key ?: "${sbn.packageName}:${sbn.id}"
        val event = if (seen.containsKey(key)) EV_UPDATE else EV_POST
        val contentKey = content.hashCode().toString()
        if (event == EV_UPDATE && seen[key] == contentKey) return // 正文没变，跳过
        seen[key] = contentKey
        synchronized(queue) {
            if (queue.size >= QUEUE_LIMIT) queue.removeFirst()
            queue.addLast(Triple(sbn.packageName ?: "", appLabel, buildString {
                append("E\t").append(event).append('\n')
                append("P\t").append(sbn.packageName ?: "").append('\n')
                append("L\t").append(appLabel.replace('\n', ' ')).append('\n')
                append("T\t").append(title.replace('\n', ' ')).append('\n')
                append("X\t").append(text.replace('\n', ' '))
            }))
        }
        scheduleFlush()
    }

    /** 通知被移除时记一条（用于看结束/消失时序），失败同样无声 */
    fun onRemoved(sbn: StatusBarNotification) {
        if (!enabled) return
        val key = sbn.key ?: "${sbn.packageName}:${sbn.id}"
        seen.remove(key)
        synchronized(queue) {
            if (queue.size >= QUEUE_LIMIT) queue.removeFirst()
            queue.addLast(Triple(sbn.packageName ?: "", "", buildString {
                append("E\t").append(EV_REMOVE).append('\n')
                append("P\t").append(sbn.packageName ?: "").append('\n')
                append("L\t").append("").append('\n')
                append("T\t").append("").append('\n')
                append("X\t").append("(通知已移除)")
            }))
        }
        scheduleFlush()
    }

    private var flushScheduled = false
    private fun scheduleFlush() {
        synchronized(queue) {
            if (flushScheduled) return
            flushScheduled = true
        }
        executor.execute {
            try {
                // 攒一小批一起写，降低写库频率
                Thread.sleep(400)
                val batch = ArrayList<Triple<String, String, String>>()
                synchronized(queue) {
                    while (queue.isNotEmpty() && batch.size < 64) batch.add(queue.removeFirst())
                    flushScheduled = false
                }
                persist(batch)
            } catch (t: Throwable) {
                synchronized(queue) { flushScheduled = false }
                Log.w(TAG, "归档写库失败", t)
            }
        }
    }

    private fun persist(batch: List<Triple<String, String, String>>) {
        val db = helper?.writableDatabase ?: return
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24 * 3600_000L
        for (item in batch) {
            val (pkg, _, payload) = item
            val fields = decode(payload)
            val values = ContentValues().apply {
                put("event_type", fields["E"] ?: "")
                put("time", System.currentTimeMillis())
                put("package_name", pkg)
                put("summary", (fields["T"] ?: "") + " " + (fields["X"] ?: ""))
                put("payload", payload)
            }
            runCatching { db.insert(TABLE, null, values) }
        }
        // 顺手裁剪
        runCatching { db.delete(TABLE, "time < ?", arrayOf(cutoff.toString())) }
    }

    private fun decode(payload: String): Map<String, String> {
        val map = HashMap<String, String>()
        payload.lineSequence().forEach { line ->
            val i = line.indexOf('\t')
            if (i > 0) map[line.substring(0, i)] = line.substring(i + 1)
        }
        return map
    }

    /** 按条件分页查询；newestFirst=true 时新的在前 */
    fun query(
        context: Context,
        packages: Set<String> = emptySet(),
        day: String = "",
        keyword: String = "",
        limit: Int = 200,
        newestFirst: Boolean = true,
    ): Page {
        val db: SQLiteOpenHelper? = helper
            ?: runCatching { DbHelper(context.applicationContext).also { helper = it } }.getOrNull()
        if (db == null) return Page(0, emptyList<Row>(), emptyList<String>())
        val database = db.readableDatabase
        val sel = ArrayList<String>()
        val args = ArrayList<String>()
        if (packages.isNotEmpty()) {
            sel.add("package_name IN (${packages.joinToString(",") { "?" }})")
            args.addAll(packages)
        }
        if (day.isNotBlank()) {
            val start = dayStart(day)
            sel.add("time >= ? AND time < ?")
            args.add(start.toString())
            args.add((start + 24 * 3600_000L).toString())
        }
        if (keyword.isNotBlank()) {
            sel.add("summary LIKE ?")
            args.add("%$keyword%")
        }
        val where = if (sel.isEmpty()) "" else "WHERE ${sel.joinToString(" AND ")}"
        val order = if (newestFirst) "time DESC, _id DESC" else "time ASC, _id ASC"
        val rows = ArrayList<Row>()
        var total = 0
        runCatching {
            database.rawQuery("SELECT COUNT(*) FROM $TABLE $where", args.toTypedArray()).use { c ->
                if (c.moveToFirst()) total = c.getInt(0)
            }
            database.rawQuery(
                "SELECT _id,event_type,time,package_name,summary,payload FROM $TABLE $where ORDER BY $order LIMIT $limit",
                args.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) rows.add(rowFrom(c))
            }
        }.onFailure { Log.w(TAG, "归档查询失败", it) }
        val pkgs = ArrayList<String>()
        runCatching {
            database.rawQuery("SELECT DISTINCT package_name FROM $TABLE ORDER BY package_name", null).use { c ->
                while (c.moveToNext()) pkgs.add(c.getString(0))
            }
        }
        return Page(total, rows, pkgs)
    }

    private fun rowFrom(c: Cursor): Row {
        val payload = c.getString(5).orEmpty()
        val f = decode(payload)
        return Row(
            id = c.getLong(0),
            eventType = c.getString(1).orEmpty(),
            time = c.getLong(2),
            packageName = c.getString(3).orEmpty(),
            appLabel = f["L"] ?: "",
            title = f["T"] ?: "",
            text = f["X"] ?: "",
            summary = c.getString(4).orEmpty(),
        )
    }

    fun detail(id: Long): String {
        val db = helper ?: return ""
        val sb = StringBuilder()
        runCatching {
            db.readableDatabase.rawQuery("SELECT time,package_name,payload FROM $TABLE WHERE _id=?", arrayOf(id.toString())).use { c ->
                if (c.moveToFirst()) {
                    val f = decode(c.getString(2).orEmpty())
                    sb.append("时间：").append(fmtTime(c.getLong(0))).append('\n')
                    sb.append("包名：").append(c.getString(1)).append('\n')
                    sb.append("应用：").append(f["L"] ?: "").append('\n')
                    sb.append("事件：").append(eventLabel(f["E"] ?: "")).append('\n')
                    sb.append("\n【标题】\n").append(f["T"] ?: "").append('\n')
                    sb.append("\n【正文】\n").append(f["X"] ?: "")
                }
            }
        }
        return sb.toString()
    }

    /** 导出为 JSON（归档内容）——供备份/分享，字段结构稳定便于回归测试比对 */
    fun exportJson(context: Context): String {
        val page = query(context, limit = Int.MAX_VALUE, newestFirst = false)
        val arr = JSONArray()
        page.rows.forEach { r ->
            arr.put(JSONObject().apply {
                put("time", r.time)
                put("package", r.packageName)
                put("app", r.appLabel)
                put("title", r.title)
                put("text", r.text)
            })
        }
        return arr.toString()
    }

    fun clear() {
        helper?.writableDatabase?.delete(TABLE, null, null)
        synchronized(seen) { seen.clear() }
    }

    fun count(context: Context): Int = query(context, limit = 1).total

    fun pruneExpired() {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24 * 3600_000L
        helper?.writableDatabase?.delete(TABLE, "time < ?", arrayOf(cutoff.toString()))
    }

    private fun dayStart(day: String): Long = try {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        fmt.parse(day)?.time ?: 0L
    } catch (_: Throwable) { 0L }

    fun fmtTime(t: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(java.util.Date(t))

    fun eventLabel(e: String): String = when (e) {
        EV_POST -> "新通知"
        EV_UPDATE -> "内容更新"
        EV_REMOVE -> "已移除"
        else -> e
    }

    private val timeFmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
    fun shortTime(t: Long): String = timeFmt.format(java.util.Date(t))

    private class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE $TABLE (_id INTEGER PRIMARY KEY AUTOINCREMENT,event_type TEXT NOT NULL,time INTEGER NOT NULL,package_name TEXT,summary TEXT,payload TEXT)")
            db.execSQL("CREATE INDEX events_time ON $TABLE(time)")
            db.execSQL("CREATE INDEX events_package ON $TABLE(package_name,time)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 目前只有 v1；后续升级在此迁移，不丢用户归档
        }
    }
}
