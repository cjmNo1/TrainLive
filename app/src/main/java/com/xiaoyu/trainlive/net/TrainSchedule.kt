package com.xiaoyu.trainlive.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 12306 官方时刻表查询 —— 用来补「几点到达」。
 *
 * 背景：订票 App「添加到日历」写进去的事件，时长经常是 1 小时占位
 * （G2483 北京北 13:02 → 包头 17:03，日历里却是 13:02–14:02），
 * 票面到达时刻根本没写。这里用两个公开接口把计划到达时刻查回来：
 *
 *   1. GET https://search.12306.cn/search/v1/train/search?keyword=G2483&date=20261213
 *      → 拿到内部车次号 train_no
 *   2. GET https://kyfw.12306.cn/otn/czxx/queryByTrainNo?train_no=..&depart_date=2026-12-13
 *      → 拿到沿途各站的到发时刻，取目的站那一站
 *
 * 只读公开数据、不带任何账号信息，查到的结果缓存 12 小时。
 * 全程失败都返回 0，由调用方回落到「—」或手动补的值。
 */
object TrainSchedule {

    private const val TAG = "TrainSchedule"
    private const val PREFS = "trainlive_schedule"
    private const val TTL = 12 * 60 * 60_000L
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; MZ) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 查某种车次在目的站的计划到达时刻（毫秒）；查不到返回 0 */
    fun lookupArrival(
        context: Context,
        trainNo: String,
        toStation: String,
        departAt: Long,
    ): Long {
        val code = trainNo.trim().uppercase()
        if (code.isEmpty() || departAt <= 0L) return 0L
        val ymd = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date(departAt))
        val ymdDash = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(departAt))
        val key = "$code|$ymd"
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // 1) 缓存
        sp.getString(key, null)?.let { raw ->
            val p = raw.split("\t")
            val ts = p.getOrNull(2)?.toLongOrNull() ?: 0L
            if (p.size >= 2 && System.currentTimeMillis() - ts in 0..TTL) {
                val t = toMillis(departAt, p[1])
                if (t > 0L) {
                    Log.d(TAG, "命中缓存 $code -> ${p[0]} ${p[1]}")
                    return t
                }
            }
        }

        // 2) 车次号 → 内部 train_no
        //
        // 联网前先看一眼有没有网：飞行模式、高铁进隧道时根本没信号，
        // 硬发请求只会白等 8 秒连接超时（弱信号下还可能卡满 8+8 秒）。
        // 这里直接返回 0，交给调用方的退避逻辑，卡片继续按已知信息渲染。
        // 缓存命中在上面已经返回了，所以离线时「查过一次」的车次仍然可用。
        if (!hasNetwork(context)) {
            Log.d(TAG, "当前无网络，跳过时刻表查询 $code")
            return 0L
        }
        val inner = searchTrainNo(code, ymd) ?: run {
            Log.w(TAG, "查不到车次 $code（$ymd）")
            return 0L
        }

        // 3) 时刻表
        val stops = queryStops(inner, ymdDash) ?: run {
            Log.w(TAG, "取不到时刻表 train_no=$inner")
            return 0L
        }
        if (stops.isEmpty()) return 0L

        val target = stops.firstOrNull { sameStation(it.name, toStation) } ?: stops.last()
        val hhmm = target.arrive.takeIf { it.matches(Regex("""\d{1,2}:\d{2}""")) }
            ?: target.depart.takeIf { it.matches(Regex("""\d{1,2}:\d{2}""")) }
        val millis = toMillis(departAt, hhmm ?: return 0L)
        if (millis <= departAt) {
            Log.w(TAG, "到达时刻 $hhmm 早于发车，按次日处理失败")
            return 0L
        }

        sp.edit().putString(key, "${target.name}\t$hhmm\t${System.currentTimeMillis()}").apply()
        Log.d(TAG, "$code 到达 ${target.name} $hhmm -> $millis")
        return millis
    }

    private data class Stop(val name: String, val arrive: String, val depart: String)

    /**
     * 当前是否有可用网络。
     *
     * 取不到就当成「有网」（返回 true）：权限、ROM 差异、异常都不该把
     * 正常查询挡掉 —— 真没网时后续请求自己会失败，代价只是多等一次超时。
     */
    private fun hasNetwork(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /** 站名比较：忽略「站」后缀与空格 */
    private fun sameStation(a: String, b: String): Boolean {
        fun norm(s: String) = s.replace(" ", "").removeSuffix("站")
        return b.isNotBlank() && norm(a) == norm(b)
    }

    /** 「17:03」→ 发车当天的毫秒；早于发车视为次日（跨零点车次） */
    private fun toMillis(departAt: Long, hhmm: String): Long {
        val parts = hhmm.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return 0L
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return 0L
        if (h !in 0..23 || m !in 0..59) return 0L
        val cal = Calendar.getInstance().apply {
            timeInMillis = departAt
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var t = cal.timeInMillis
        if (t < departAt - 2 * 60 * 60_000L) t += 24 * 60 * 60_000L
        return t
    }

    private fun searchTrainNo(code: String, ymd: String): String? = runCatching {
        val url = "https://search.12306.cn/search/v1/train/search" +
            "?keyword=${URLEncoder.encode(code, "UTF-8")}&date=$ymd"
        val json = get(url) ?: return@runCatching null
        val arr = JSONObject(json).optJSONArray("data") ?: return@runCatching null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            // keyword 是模糊匹配（G1 会带出 G10/G11），必须精确比对车次
            if (o.optString("station_train_code").equals(code, ignoreCase = true)) {
                return@runCatching o.optString("train_no").takeIf { it.isNotBlank() }
            }
        }
        null
    }.getOrNull()

    private fun queryStops(trainNo: String, ymdDash: String): List<Stop>? = runCatching {
        val url = "https://kyfw.12306.cn/otn/czxx/queryByTrainNo" +
            "?train_no=${URLEncoder.encode(trainNo, "UTF-8")}" +
            "&from_station_telecode=&to_station_telecode=&depart_date=$ymdDash"
        val json = get(url) ?: return@runCatching null
        val rows = JSONObject(json).optJSONObject("data")?.optJSONArray("data")
            ?: return@runCatching null
        val list = ArrayList<Stop>(rows.length())
        for (i in 0 until rows.length()) {
            val o = rows.getJSONObject(i)
            list.add(
                Stop(
                    name = o.optString("station_name"),
                    arrive = o.optString("arrive_time"),
                    depart = o.optString("start_time"),
                )
            )
        }
        list
    }.getOrNull()

    private fun get(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/json, text/javascript, */*; q=0.01")
            setRequestProperty("Referer", "https://www.12306.cn/index/")
        }
        try {
            if (conn.responseCode != 200) {
                Log.w(TAG, "HTTP ${conn.responseCode} $url")
                return@runCatching null
            }
            BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
