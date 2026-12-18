package com.xiaoyu.trainlive.widget

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 真实天气：定位 → Open-Meteo（免费、无需 key）→ 缓存。
 *
 * 链路：
 *   1) 取最后一次定位（GPS/网络缓存点，不主动开 GPS、不耗电）；没有定位权限就读缓存坐标
 *   2) GET api.open-meteo.com/v1/forecast?latitude=&longitude=&current=...&daily=...
 *   3) 城市名用 Android 系统 Geocoder 反查（系统能力，免 key），失败沿用上次城市
 *   4) 结果写 SharedPreferences（含时间戳）；插件只读缓存，不联网
 *
 * 拉取时机：App 启动 / 权限向导给定位权限后 / 时钟整点 TICK 每 30 分钟一次。
 * 全程失败都静默保留上次缓存，不影响插件显示。
 */
object WeatherRepo {

    private const val TAG = "WeatherRepo"
    private const val PREFS = "clock_widget"
    private const val K_LAT = "lat"
    private const val K_LON = "lon"
    private const val K_CITY = "city"
    private const val K_COND = "cond"
    private const val K_TEMP = "temp"
    private const val K_FEEL = "feel"
    private const val K_HUMID = "humid"
    private const val K_WIND = "wind"
    private const val K_AQI = "aqi"
    private const val K_UPDATED = "weather_updated"
    private const val CACHE_TTL_MS = 30 * 60_000L

    private fun sp(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 插件读缓存：没拉过就给一组「—」占位，不写死假天气 */
    fun cached(context: Context): ClockWidgets.Weather {
        val p = sp(context)
        return ClockWidgets.Weather(
            city = p.getString(K_CITY, "定位中…")!!,
            cond = p.getString(K_COND, "—")!!,
            temp = p.getString(K_TEMP, "—°")!!,
            feel = p.getString(K_FEEL, "—")!!,
            humid = p.getString(K_HUMID, "—")!!,
            wind = p.getString(K_WIND, "—")!!,
            aqi = p.getString(K_AQI, "")!!,
        )
    }

    fun isStale(context: Context): Boolean =
        System.currentTimeMillis() - sp(context).getLong(K_UPDATED, 0L) > CACHE_TTL_MS

    /** 后台拉取，线程内完成，回调是否成功 */
    fun refresh(context: Context, onDone: (Boolean) -> Unit = {}) {
        Thread {
            val ok = runCatching { doFetch(context) }.getOrElse {
                Log.w(TAG, "天气拉取失败: ${it.message}")
                false
            }
            onDone(ok)
        }.start()
    }

    private fun doFetch(context: Context): Boolean {
        val app = context.applicationContext
        // Flyme 上 getLastKnownLocation 常返回 null（系统只给「请求过定位的 App」缓存），
        // 所以先读缓存，拿不到就主动发一次单次定位请求（网络优先，最多等 6 秒）。
        var coords = lastLocation(app)
        if (coords == null) {
            Log.d(TAG, "无缓存定位，主动请求单次定位…")
            coords = requestFreshLocation(app)
        }
        val p = sp(app)
        // 没定位权限 / 没定位点时，沿用上次的经纬度；都没有就放弃
        val lat: Double
        val lon: Double
        if (coords != null) {
            lat = coords.first
            lon = coords.second
            p.edit().putFloat(K_LAT, lat.toFloat()).putFloat(K_LON, lon.toFloat()).apply()
        } else {
            if (!p.contains(K_LAT) || !p.contains(K_LON)) {
                Log.w(TAG, "无定位且无缓存坐标，跳过天气拉取")
                return false
            }
            lat = p.getFloat(K_LAT, 0f).toDouble()
            lon = p.getFloat(K_LON, 0f).toDouble()
        }

        // Open-Meteo：当前天气 + 未来 5 天
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min" +
            "&timezone=Asia%2FShanghai&forecast_days=5"
        val json = get(url) ?: return false
        val root = JSONObject(json)
        val cur = root.optJSONObject("current") ?: return false
        val daily = root.optJSONObject("daily") ?: return false

        val temp = fmt(cur.optDouble("temperature_2m")) + "°C"
        val feel = fmt(cur.optDouble("apparent_temperature")) + "°"
        val humid = cur.optInt("relative_humidity_2m").toString() + "%"
        val windKmh = cur.optDouble("wind_speed_10m")
        val wind = windLabel(windKmh, cur.optInt("weather_code"))
        val code = cur.optInt("weather_code")
        val cond = wmoToCond(code)

        // 逐日天气（今天 + 4 天）写进缓存，插件 7 列里后 4 列取这里
        val fc = StringBuilder()
        val codes = daily.optJSONArray("weather_code")
        val tmax = daily.optJSONArray("temperature_2m_max")
        val tmin = daily.optJSONArray("temperature_2m_min")
        if (codes != null && tmax != null && tmin != null) {
            for (i in 0 until minOf(5, codes.length())) {
                if (i > 0) fc.append('|')
                fc.append(codes.optInt(i)).append(',')
                    .append(fmt(tmax.optDouble(i))).append(',')
                    .append(fmt(tmin.optDouble(i)))
            }
        }

        // 城市名：系统 Geocoder 反查（免 key），失败沿用上次
        val city = reverseCity(app, lat, lon) ?: p.getString(K_CITY, "附近")!!

        p.edit()
            .putString(K_CITY, city)
            .putString(K_COND, cond)
            .putString(K_TEMP, temp)
            .putString(K_FEEL, feel)
            .putString(K_HUMID, humid)
            .putString(K_WIND, wind)
            .putString(K_AQI, "")
            .putString("forecast", fc.toString())
            .putLong(K_UPDATED, System.currentTimeMillis())
            .apply()
        Log.i(TAG, "天气已更新: $city $cond $temp 体感$feel 湿度$humid $wind")
        return true
    }

    /** 插件取逐日天气：返回 (天气文案, 温度, 图标 code) 列表，最多 5 天 */
    fun forecast(context: Context): List<Triple<String, String, Int>> {
        val raw = sp(context).getString("forecast", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('|').mapNotNull { seg ->
            val x = seg.split(',')
            if (x.size < 3) return@mapNotNull null
            val code = x[0].toIntOrNull() ?: return@mapNotNull null
            Triple(wmoToCond(code), "${x[2]}/${x[1]}°", iconCode(code))
        }
    }

    private fun lastLocation(context: Context): Pair<Double, Double>? {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (provider in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        return best?.let { it.latitude to it.longitude }
    }

    /**
     * 主动请求一次定位（同步等待，最多 6 秒）。
     * 在后台线程调用，用 Looper.getMainLooper() 注册监听，拿到第一个 fix 即返回。
     * 网络定位优先（快、省电）；网络 provider 关了才用 GPS。任何失败返回 null，
     * 由 doFetch 回落到缓存坐标。
     */
    private fun requestFreshLocation(context: Context): Pair<Double, Double>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val latch = CountDownLatch(1)
        val result = arrayOfNulls<Location>(1)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                result[0] = location
                latch.countDown()
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) { latch.countDown() }
        }
        // 网络优先，GPS 兜底；只注册已启用的 provider
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) return null
        try {
            for (provider in providers) {
                runCatching { lm.requestSingleUpdate(provider, listener, Looper.getMainLooper()) }
            }
            latch.await(6, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            Log.w(TAG, "主动定位异常: ${e.message}")
        } finally {
            runCatching { lm.removeUpdates(listener) }
        }
        return result[0]?.let { it.latitude to it.longitude }
    }

    private fun reverseCity(context: Context, lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        return runCatching {
            val g = Geocoder(context, Locale.CHINA)
            val list = if (Build.VERSION.SDK_INT >= 33) {
                @Suppress("UNCHECKED_CAST")
                g.getFromLocation(lat, lon, 1) as List<android.location.Address>?
            } else {
                @Suppress("DEPRECATION")
                g.getFromLocation(lat, lon, 1)
            }
            val a = list?.firstOrNull() ?: return@runCatching null
            // 优先「区/县」，其次城市，最后 locality
            a.subAdminArea ?: a.locality ?: a.adminArea ?: a.featureName
        }.getOrNull()
    }

    private fun get(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 12_000
        conn.readTimeout = 12_000
        conn.requestMethod = "GET"
        return try {
            if (conn.responseCode != 200) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun fmt(v: Double): String = when {
        v.isNaN() -> "—"
        v % 1.0 < 0.1 || v % 1.0 > 0.9 -> v.toInt().toString()
        else -> String.format(Locale.CHINA, "%.1f", v)
    }

    /** WMO 天气码 → 中文（Open-Meteo 文档标准表） */
    private fun wmoToCond(code: Int): String = when (code) {
        0 -> "晴"
        1, 2 -> "多云"
        3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55, 56, 57 -> "小雨"
        61, 63, 65, 66, 67 -> "中雨"
        71, 73, 75, 77 -> "小雪"
        80, 81, 82 -> "阵雨"
        85, 86 -> "阵雪"
        95 -> "雷阵雨"
        96, 99 -> "雷暴"
        else -> "多云"
    }

    private fun iconCode(code: Int): Int = when {
        code == 0 -> 0            // 晴
        code in 1..3 -> 1         // 多云/阴
        code in 45..48 -> 1
        code in 51..67 || code in 80..82 -> 2  // 雨
        code >= 71 -> 3           // 雪/雷
        else -> 1
    }

    private fun windLabel(kmh: Double, code: Int): String {
        val level = when {
            kmh < 1 -> 0
            kmh < 6 -> 1
            kmh < 12 -> 2
            kmh < 20 -> 3
            kmh < 29 -> 4
            kmh < 39 -> 5
            kmh < 50 -> 6
            else -> 7
        }
        return "${windDir(code)}${level}级"
    }

    private fun windDir(code: Int): String = "风" // 方向 API 未取；用「风N级」简洁表达
}
