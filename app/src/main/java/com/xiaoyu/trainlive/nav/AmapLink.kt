package com.xiaoyu.trainlive.nav

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 高德「结构化导航」取数：绑定高德自带的 Link SDK 服务（车机/眼镜用的那套 AIDL），
 * 拿 maneuverID / 到本段末距离 / 到终点距离 / 剩余时间 / 当前与下一段路名。
 *
 * 这条路不需要 root、不需要注入高德进程：普通 App 用 bindService 即可，
 * 前提是高德地图在跑（导航中一定在跑），并且清单里声明了包可见性 <queries>。
 * 回调外层 bizType=113，datas 里 type 4 是每秒的引导更新，type 5 是转向变化，
 * type 100/200 是导航结束。
 *
 * 失败不放弃：按 2s→15s 退避重试，之后转 30s 慢速重试，直到导航结束调用 stop()。
 * Link 断了或没数据时，上层（NavLiveManager）退回通知文案兜底。
 */
object AmapLink {

    private const val TAG = "NavLink"
    const val MAP_PKG = "com.autonavi.minimap"
    private const val ACTION = "com.autonavi.minimap.service.NAVIGATION_SERVICE"
    private const val SERVICE = "com.amap.bundle.wearable.connect.glass.AmapLinkService"
    private const val CONTROL = "com.amap.linksdk.aidldefine.ILinkSdkControl"
    private const val CALLBACK = "com.amap.linksdk.aidldefine.ILinkSdkCallback"

    /** 超过这个时间没更新 → 认为数据陈旧（文案标「信号弱」），但数据还留着 */
    private const val STALE_MS = 15_000L
    /** 真正丢弃最后一份数据的时限：隧道/地库断流十几分钟很常见，别急着丢 */
    private const val HOLD_MS = 10 * 60_000L
    private const val MAX_ATTEMPTS = 8
    private const val SLOW_RETRY_MS = 30_000L
    private const val MAX_BYTES = 4 * 1024 * 1024

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "trainlive-amap-link").apply { isDaemon = true }
    }

    private var app: Context? = null
    private var mapUid = -1
    private var conn: ServiceConnection? = null
    private var attempts = 0
    /** 还在导航中（希望保持绑定）；stop() 才置 false，慢速重试只看它 */
    private var wanting = false
    private var slowMode = false
    private var lastAttemptAt = 0L
    private var generation = 0L
    private var bound = false
    private var registered = false
    private var lastNotifyAt = 0L
    @Volatile
    private var guide: NavGuide? = null

    /** 引导数据变化（主线程回调）；上层据此刷新实况卡 */
    var onUpdate: ((NavGuide) -> Unit)? = null

    val isBound: Boolean get() = bound

    // ---------------------------------------------------------------- 生命周期

    fun ensureStarted(context: Context) {
        app = context.applicationContext
        wanting = true
        if (bound || conn != null) return
        val now = SystemClock.elapsedRealtime()
        if (slowMode && now - lastAttemptAt < 5_000L) return
        bind()
    }

    fun stop() {
        wanting = false
        val c = app
        val cc = conn
        conn = null
        bound = false
        registered = false
        if (c != null && cc != null) runCatching { c.unbindService(cc) }
        generation++
        guide = null
        attempts = 0
        slowMode = false
    }

    private fun bind() {
        val c = app ?: return
        if (!wanting) return
        if (!slowMode && attempts >= MAX_ATTEMPTS) {
            slowMode = true
            Log.d(TAG, "连续失败 $attempts 次，转入 ${SLOW_RETRY_MS / 1000}s 慢速重试")
            main.postDelayed({ if (wanting && !bound && conn == null) bind() }, SLOW_RETRY_MS)
            return
        }
        attempts++
        lastAttemptAt = SystemClock.elapsedRealtime()
        val token = ++generation
        if (mapUid < 0) {
            mapUid = runCatching {
                c.packageManager.getApplicationInfo(MAP_PKG, 0).uid
            }.getOrDefault(-1)
        }
        if (mapUid < 0) {
            Log.d(TAG, "高德地图未安装")
            return
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null || token != generation) return
                bound = true
                attempts = 0
                slowMode = false
                worker.execute { register(service, token) }
            }

            override fun onServiceDisconnected(name: ComponentName?) = retry(token, "服务断开")

            override fun onBindingDied(name: ComponentName?) = retry(token, "绑定失效")

            override fun onNullBinding(name: ComponentName?) = retry(token, "空绑定")
        }
        conn = connection
        val intent = Intent(ACTION).setComponent(ComponentName(MAP_PKG, SERVICE))
        val ok = runCatching {
            c.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.onFailure {
            Log.d(TAG, "bind 异常: ${it.javaClass.simpleName}:${it.message}")
        }.getOrDefault(false)
        Log.d(TAG, "bind=$ok 第 $attempts 次")
        if (!ok) {
            retry(token, "bind 被拒")
        } else {
            main.postDelayed({
                if (token == generation && !registered) retry(token, "认证/注册超时")
            }, 12_000)
        }
    }

    private fun retry(token: Long, reason: String) {
        if (token != generation) return
        generation++
        registered = false
        bound = false
        val c = app
        val cc = conn
        conn = null
        if (c != null && cc != null) runCatching { c.unbindService(cc) }
        val delay = if (slowMode) SLOW_RETRY_MS
        else (2_000L * attempts.coerceAtLeast(1)).coerceAtMost(15_000L)
        Log.d(TAG, "$reason，${delay}ms 后重试（第 $attempts 次）")
        main.postDelayed({ if (wanting && !bound && conn == null) bind() }, delay)
    }

    /** 认证 + 注册回调 + 请求一次关键引导（只读，不改高德任何配置） */
    private fun register(service: IBinder, token: Long) {
        if (token != generation) return
        try {
            if (service.interfaceDescriptor != CONTROL) {
                retry(token, "接口描述符不符：${service.interfaceDescriptor}")
                return
            }
            val auth = call(service, 1).let { reply ->
                try {
                    JSONObject(reply.readString().orEmpty())
                } finally {
                    reply.recycle()
                }
            }
            val ok = auth.optString("status") == "success"
            Log.d(TAG, "authenticate=${if (ok) "success" else auth.optString("status")}")
            if (!ok) {
                retry(token, "认证未通过")
                return
            }
            val accepted = call(service, 3) { it.writeStrongBinder(callback) }.let { reply ->
                try {
                    reply.readInt() != 0
                } finally {
                    reply.recycle()
                }
            }
            registered = accepted
            Log.d(TAG, "registered=$accepted")
            if (!accepted) {
                retry(token, "注册被拒")
                return
            }
            attempts = 0
            slowMode = false
            val authToken = auth.optJSONObject("data")?.optString("token").orEmpty()
            if (authToken.isNotEmpty()) {
                for (cmd in intArrayOf(7, 5)) {
                    val request = JSONObject()
                        .put("cmd", cmd)
                        .put("requestId", (System.nanoTime() % 900_000 + 100_000).toInt())
                        .put("token", authToken)
                        .put("sessionId", "trainlive-$token")
                    runCatching {
                        call(service, 2) { it.writeString(request.toString()) }.let { reply ->
                            try {
                                val r = JSONObject(reply.readString().orEmpty())
                                Log.d(TAG, "query cmd=$cmd status=${r.optString("status")}")
                            } finally {
                                reply.recycle()
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            retry(token, "注册异常：${e.javaClass.simpleName}")
        }
    }

    private fun call(target: IBinder, code: Int, write: (Parcel) -> Unit = {}): Parcel {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(CONTROL)
            write(request)
            check(target.transact(code, request, reply, 0)) { "transact $code 返回 false" }
            reply.readException()
            reply
        } catch (e: Exception) {
            reply.recycle()
            throw e
        } finally {
            request.recycle()
        }
    }

    // ---------------------------------------------------------------- 回调

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CALLBACK)
                return true
            }
            if (code !in 1..2) return false
            if (Binder.getCallingUid() != mapUid) return false
            data.enforceInterface(CALLBACK)
            try {
                if (code == 1) {
                    val text = data.readString() ?: return true
                    if (text.length <= 131_072) worker.execute { handleRaw(text) }
                } else {
                    // 真实 AIDL 布局是「字符串 metadata + ParcelFileDescriptor」，
                    // 漏读字符串会把整包截断在 64KiB。
                    val metadata = data.readString()
                    val fd = if (data.readInt() != 0) {
                        ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    } else {
                        null
                    }
                    if (fd != null) {
                        worker.execute {
                            try {
                                ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                                    val text = readAll(input)
                                    if (text.isNotEmpty()) {
                                        val meta = runCatching { JSONObject(metadata.orEmpty()) }.getOrNull()
                                        Log.d(
                                            TAG,
                                            "fd payload chars=${text.length} meta=${meta?.optLong("dataLength", -1)}",
                                        )
                                        handleRaw(text)
                                    }
                                }
                            } catch (e: Exception) {
                                Log.d(TAG, "fd payload error: ${e.message}")
                            } finally {
                                runCatching { fd.close() }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "callback parse error: ${e.message}")
            }
            reply?.writeNoException()
            return true
        }
    }

    private fun readAll(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_BYTES) break
            out.write(buf, 0, n)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private fun handleRaw(raw: String) {
        val plain = decodeEnvelope(raw) ?: return
        val text = payload.accept(plain, SystemClock.elapsedRealtime()) ?: return
        handleBusiness(text)
    }

    // ---------------------------------------------------------------- 解封装

    /** 外层可能是 {encrypted:true,content}，也可能是 base64 的 [idSize][id][keySize][key][nonce][GCM] */
    private fun decodeEnvelope(raw: String): String? = runCatching {
        var content = raw.trim()
        if (content.startsWith("{")) {
            val json = JSONObject(content)
            if (!json.optBoolean("encrypted", false)) return@runCatching content
            content = json.optString("content")
            if (content.isEmpty()) return@runCatching null
        }
        val bytes = Base64.decode(content, Base64.DEFAULT)
        require(bytes.size in 36..MAX_BYTES * 2)
        val b = ByteBuffer.wrap(bytes)
        val idSize = b.int
        require(idSize in 1..99 && b.remaining() >= idSize + 4)
        val id = ByteArray(idSize).also { b.get(it) }
        val keySize = b.int
        require(keySize in setOf(16, 24, 32) && b.remaining() >= keySize + 28)
        val key = ByteArray(keySize).also { b.get(it) }
        val nonce = ByteArray(12).also { b.get(it) }
        val encrypted = ByteArray(b.remaining()).also { b.get(it) }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, nonce),
            )
            cipher.updateAAD(id)
            val plain = cipher.doFinal(encrypted).toString(Charsets.UTF_8)
            val json = runCatching { JSONObject(plain) }.getOrNull()
            if (json != null && json.length() == 1 && json.has("data") && json.opt("data") is String) {
                json.getString("data")
            } else {
                plain
            }
        } finally {
            key.fill(0)
        }
    }.getOrNull()

    /** 大包走 begin_transfer / chunk_data / end_transfer 分片，小包直接过 */
    private object payload {
        private class Transfer(val size: Int, val chunks: Array<ByteArray?>, val started: Long) {
            var bytes = 0
        }

        private val transfers = LinkedHashMap<String, Transfer>()

        @Synchronized
        fun accept(raw: String, now: Long): String? = runCatching {
            transfers.entries.removeAll { now - it.value.started > 10_000 }
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@runCatching raw
            val type = json.optString("type")
            if (type !in setOf("begin_transfer", "chunk_data", "end_transfer")) return@runCatching raw
            val id = json.optString("transferId")
            if (id.length !in 1..100) return@runCatching null
            when (type) {
                "begin_transfer" -> {
                    transfers.remove(id)
                    if (transfers.size >= 2) return@runCatching null
                    val size = json.optLong("totalSize", json.optLong("total_size", -1))
                    val count = json.optLong("totalChunks", -1)
                    if (size !in 1..MAX_BYTES.toLong() || count !in 1..128) return@runCatching null
                    transfers[id] = Transfer(size.toInt(), arrayOfNulls(count.toInt()), now)
                    null
                }
                "chunk_data" -> {
                    val t = transfers[id] ?: return@runCatching null
                    val index = json.optLong("chunkIndex", -1)
                    val encoded = json.optString("data")
                    if (index < 0 || index >= t.chunks.size || encoded.length > 65_536) {
                        transfers.remove(id)
                        return@runCatching null
                    }
                    val bytes = Base64.decode(encoded, Base64.DEFAULT)
                    val old = t.chunks[index.toInt()]
                    if (old != null) {
                        if (!old.contentEquals(bytes)) transfers.remove(id)
                        return@runCatching null
                    }
                    if (bytes.size > 32_768 || t.bytes + bytes.size > t.size) {
                        transfers.remove(id)
                        return@runCatching null
                    }
                    t.chunks[index.toInt()] = bytes
                    t.bytes += bytes.size
                    null
                }
                else -> {
                    val t = transfers.remove(id) ?: return@runCatching null
                    if (json.optString("status") != "success" || t.bytes != t.size ||
                        t.chunks.any { it == null }
                    ) {
                        return@runCatching null
                    }
                    val out = ByteArrayOutputStream(t.size)
                    t.chunks.forEach { out.write(it!!) }
                    out.toByteArray().toString(Charsets.UTF_8)
                }
            }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- 业务

    private val maneuvers = mapOf(
        2 to "左转", 3 to "右转", 4 to "向左前方行驶", 5 to "向右前方行驶",
        6 to "向左后方转弯", 7 to "向右后方转弯", 8 to "掉头", 9 to "直行",
        11 to "进入环岛", 12 to "驶出环岛", 19 to "掉头", 20 to "顺行",
    )

    private fun handleBusiness(text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (json.optInt("bizType") != 113) return
        val items = runCatching { JSONArray(json.optString("datas")) }.getOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        var changed = false
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val type = item.optInt("type", -1)
            val data = item.opt("data") as? JSONObject
                ?: (item.opt("data") as? String)?.let { objValue(it) }
            when (type) {
                4 -> changed = acceptGuide(data, now) || changed
                5 -> changed = acceptManeuver(data, now) || changed
                14 -> Log.d(TAG, "车道事件 lanes=${data?.optInt("laneCount", 0)}")
                100 -> changed = endGuide(false, now) || changed
                200 -> changed = endGuide(data?.optBoolean("isArrived", false) == true, now) || changed
                else -> Unit
            }
        }
        if (changed) publish(now)
    }

    private fun acceptGuide(data: JSONObject?, now: Long): Boolean {
        if (data == null) return false
        val id = data.optInt("curManeuverID", -1).takeIf { it >= 0 }
        val seg = number(data, "segmentRemainDist")
        val remain = number(data, "routeRemainDist")
        val sec = number(data, "routeRemainTime")
        val next = data.optString("nextRouteName").replace('\u0000', ' ').trim().take(60)
        val cur = data.optString("curRouteName").replace('\u0000', ' ').trim().take(60)
        guide = NavGuide(
            maneuver = id?.let { maneuvers[it] },
            maneuverId = id,
            segmentMeters = seg,
            remainMeters = remain,
            remainSec = sec,
            curRoad = cur,
            nextRoad = next,
            state = 1,
            at = now,
        )
        Log.d(
            TAG,
            "type4 maneuver=${id ?: "-"}(${maneuvers[id] ?: "未知"}) 段距=${seg ?: "-"}m " +
                "全程=${remain ?: "-"}m 剩=${sec ?: "-"}s 下一段=${next.ifEmpty { "-" }}",
        )
        return true
    }

    private fun acceptManeuver(data: JSONObject?, now: Long): Boolean {
        val id = data?.optInt("maneuverID", -1)?.takeIf { it >= 0 } ?: return false
        val cur = guide
        if (cur != null && cur.maneuverId == id) return false
        // 新方向先到、距离还没来：不沿用上个路口的距离和路名
        guide = NavGuide(
            maneuver = maneuvers[id],
            maneuverId = id,
            segmentMeters = null,
            remainMeters = cur?.remainMeters,
            remainSec = cur?.remainSec,
            curRoad = cur?.curRoad.orEmpty(),
            nextRoad = "",
            state = 1,
            at = now,
        )
        Log.d(TAG, "type5 转向变化 maneuver=$id(${maneuvers[id] ?: "未知"})")
        return true
    }

    private fun endGuide(arrived: Boolean, now: Long): Boolean {
        val cur = guide ?: return false
        guide = cur.copy(
            maneuver = null,
            maneuverId = null,
            segmentMeters = null,
            state = if (arrived) 2 else 0,
            at = now,
        )
        Log.d(TAG, if (arrived) "已到达目的地" else "导航停止")
        return true
    }

    private fun publish(now: Long) {
        val g = guide ?: return
        val force = g.state != 1
        if (!force && now - lastNotifyAt < 1_000L) return
        lastNotifyAt = now
        main.post { onUpdate?.invoke(g) }
    }

    private fun objValue(raw: String): JSONObject? = runCatching {
        var text = raw.trim()
        repeat(3) {
            if (text.startsWith("%7B", true) || text.startsWith("%22", true) || text.startsWith("%5B", true)) {
                text = java.net.URLDecoder.decode(text, "UTF-8")
            }
            val v = org.json.JSONTokener(text).nextValue()
            when (v) {
                is JSONObject -> return@runCatching v
                is String -> {
                    if (v == text) return@runCatching null
                    text = v.trim()
                }
                else -> return@runCatching null
            }
        }
        null
    }.getOrNull()

    private fun number(o: JSONObject, key: String): Long? {
        val v = o.opt(key)
        if (v !is Number) return null
        val d = v.toDouble()
        if (!d.isFinite() || d < 0) return null
        return v.toLong()
    }

    // ---------------------------------------------------------------- 对外

    /**
     * 最后一份结构化快照：10 分钟内没更新仍然返回（弱信号时靠它撑着实况卡），
     * 超过 HOLD_MS 才丢。新鲜度用 [isStale] 单独判断。
     */
    fun current(now: Long = SystemClock.elapsedRealtime()): NavGuide? {
        val g = guide ?: return null
        if (g.state != 1) return g
        if (now - g.at !in 0..HOLD_MS) return null
        return g
    }

    /** 超过 STALE_MS 没更新：数据还在，但文案要标「信号弱」 */
    fun isStale(g: NavGuide, now: Long = SystemClock.elapsedRealtime()): Boolean =
        now - g.at > STALE_MS
}
