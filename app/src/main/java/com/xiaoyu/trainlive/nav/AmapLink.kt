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
import com.xiaoyu.trainlive.diag.Diag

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
    /** 高德回调可能来自多个 uid（主包 / 分身 / wearable 进程），已确认可信的来源 */
    private val trustedCallbackUids = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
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

    // ---------------------------------------------------------------- 诊断快照（App 内可见，无需 adb）
    // Diag 缓冲只有 160 行，type4 每秒一帧，直接写会刷掉其它记录，所以只在关键节点 + 节流写。
    private var diagPhase = "未启动"
    private var diagError = ""
    @Volatile private var frameCount = 0
    @Volatile private var lastFrameAt = 0L
    private var lastDiagFrameAt = 0L
    private var lastDiagManeuver: Int? = null
    private var lastDiagRawAt = 0L
    private var diagRawCount = 0
    private var diagWalkSampleDone = false
    private var diagWalk101SampleDone = false
    private var diagWalkStructSampleDone = false
    @Volatile private var lastBiz = ""
    @Volatile private var callbackCount = 0

    private fun diag(phase: String, msg: String, error: String = "") {
        diagPhase = phase
        if (error.isNotEmpty()) diagError = error
        Diag.log("导航", msg)
    }

    /** 当前链路状态摘要，供诊断面板直接展示，一眼看出卡在哪一步 */
    fun diagSnapshot(now: Long = SystemClock.elapsedRealtime()): String {
        val g = guide
        return buildString {
            append("阶段=$diagPhase")
            if (diagError.isNotEmpty()) append(" · 错误=$diagError")
            append("\n绑定=$bound 注册=$registered 重试=$attempts${if (slowMode) "(慢速)" else ""}")
            append(" · 回调数=$callbackCount · 引导帧=$frameCount")
            if (lastFrameAt > 0L) append(" · 末帧=${(now - lastFrameAt) / 1000}s前")
            if (g != null) {
                append("\n引导: maneuver=${g.maneuverId}(${g.maneuver ?: "?"})")
                append(" 段距=${g.segmentMeters ?: "-"}m")
                append(" 剩余=${g.remainMeters ?: "-"}m/${g.remainSec ?: "-"}s")
                append(" 路名=${g.nextRoad.ifBlank { g.curRoad }.ifBlank { "-" }}")
                append(" 状态=${g.state}")
            }
            if (lastBiz.isNotEmpty()) append("\n最近帧: $lastBiz")
        }
    }

    // ---------------------------------------------------------------- 生命周期

    fun ensureStarted(context: Context) {
        app = context.applicationContext
        wanting = true
        if (bound || conn != null) return
        val now = SystemClock.elapsedRealtime()
        if (slowMode && now - lastAttemptAt < 5_000L) return
        diag("准备绑定", "启动 Link 取数：准备 bindService")
        bind()
    }

    fun stop() {
        diag("已停止", "导航结束，停止 Link 取数；累计收到 $frameCount 帧")
        wanting = false
        diagPhase = "未启动"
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
            diag("失败", "高德地图未安装（包名 $MAP_PKG 不可见或未安装）", "高德未安装/包不可见")
            return
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null || token != generation) return
                bound = true
                attempts = 0
                slowMode = false
                diag("已绑定", "bindService 成功，服务已连接，开始注册回调")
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
            diag("重试中", "bind 异常: ${it.javaClass.simpleName}:${it.message}", "bind 异常 ${it.javaClass.simpleName}")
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
                diag("失败", "接口描述符不符：实际=${service.interfaceDescriptor} 期望=$CONTROL", "接口变更/不符")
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
            if (ok) {
                diag("已认证", "authenticate=success，拿到 token")
            } else {
                diag("失败", "authenticate=${auth.optString("status")}（原始：${auth.toString().take(160)}）", "认证未通过")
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
            if (accepted) {
                diag("已注册", "registerListener 成功，等待高德推送引导帧")
            } else {
                diag("失败", "registerListener 被拒（返回 0）", "注册被拒")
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

    /**
     * 判断回调方是否为高德来源。
     * 优先用 uid 直等（最快、最常见）；不等时按 uid 反查包名，
     * 只要任一包名属于高德家族（autonavi / amap）即放行。
     * 这样即使高德用独立进程 / 分身 / 车机组件的 uid 回调，也不会误杀。
     */
    private fun isAmapCaller(callingUid: Int, mainMapUid: Int): Boolean {
        if (callingUid == mainMapUid) return true
        if (trustedCallbackUids.contains(callingUid)) return true
        val ctx = app ?: return false
        val packages = runCatching {
            ctx.packageManager.getPackagesForUid(callingUid)
        }.getOrNull()
        if (packages == null) {
            // 包可见性限制反查不到（高德分身 / 多用户空间 / 独立组件常见）。
            // 本 callback 是私有 Binder，只在注册时交给过高德服务，
            // 能正确持有并调用它的只可能是高德来源，故放行并记录 uid 供核对。
            Diag.log("导航", "回调 uid=$callingUid 包名反查受限，按私有Binder信任放行")
            return true
        }
        return packages.any { p ->
            p.contains("autonavi") || p.contains("amap")
        }
    }

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CALLBACK)
                return true
            }
            if (code !in 1..2) return false
            val callingUid = Binder.getCallingUid()
            // 高德升级 / 分身 / 车机组件可能用与 mapUid 不同的 uid 回调，
            // 只要调用方包名属于高德家族就放行，避免合法帧被 uid 校验误杀。
            if (!isAmapCaller(callingUid, mapUid)) {
                diagRaw("回调被拒：callingUid=$callingUid 期望 mapUid=$mapUid（非高德来源）")
                return false
            }
            if (callingUid != mapUid && trustedCallbackUids.add(callingUid)) {
                Diag.log("导航", "已放行高德回调：callingUid=$callingUid（主包 uid=$mapUid 不同，已按包名确认）")
            }
            data.enforceInterface(CALLBACK)
            callbackCount++
            if (callbackCount <= 3 || callbackCount % 50 == 0) {
                Diag.log("导航原始", "收到高德回调 #$callbackCount code=$code")
            }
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
        val plain = decodeEnvelope(raw)
        if (plain == null) {
            diagRaw("解封装失败（base64/AES-GCM 信封无效）：${raw.take(100)}")
            return
        }
        val text = payload.accept(plain, SystemClock.elapsedRealtime())
        if (text == null) {
            diagRaw("分片重组未完成/失败，原文：${plain.take(100)}")
            return
        }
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
        val json = runCatching { JSONObject(text) }.getOrNull()
        if (json == null) {
            diagRaw("收到回调但非 JSON：${text.take(120)}")
            return
        }
        val biz = json.optInt("bizType", -1)
        val known = biz == 113 || biz == 102 || biz == 101
        val now = SystemClock.elapsedRealtime()
        var changed = false
        var types = ""
        lastBiz = "biz=$biz"

        // 步行 bizType=101：载荷可能直接在 message 对象里（高德 17.x 实测），也可能在 datas 数组里，两者都试
        if (biz == 101) {
            val msg = json.opt("message") as? JSONObject
                ?: (json.opt("message") as? String)?.let { objValue(it) }
            if (msg != null) {
                val st = msg.optInt("status", 1)
                changed = acceptNested(msg, now, "步行(101)", if (st == 0) 0 else 1) || changed
            }
            val items = runCatching { JSONArray(json.optString("datas")) }.getOrNull()
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val t = item.optInt("type", -1)
                    types += "$t,"
                    val data = item.opt("data") as? JSONObject
                        ?: (item.opt("data") as? String)?.let { objValue(it) }
                    changed = when (t) {
                        4 -> acceptGuide(data, now) || changed
                        5 -> acceptManeuver(data, now) || changed
                        100 -> endGuide(false, now) || changed
                        200 -> endGuide(data?.optBoolean("isArrived", false) == true, now) || changed
                        else -> acceptNested(data, now) || changed
                    }
                }
            }
            if (types.isNotEmpty()) lastBiz = "biz=$biz types=[$types]"
            if (changed) {
                publish(now)
            } else if (msg == null && items == null && !diagWalk101SampleDone) {
                diagWalk101SampleDone = true
                Diag.log("导航原始", "步行 bizType=101 首帧采样（无 message/datas）：${json.toString().take(600)}")
            }
            return
        }

        val items = json.opt("datas") as? JSONArray
            ?: runCatching { JSONArray(json.optString("datas")) }.getOrNull()
        if (items == null) {
            // 没有 datas：可能是未来版本的新结构，尝试从整包里递归找结构化引导字段
            if (acceptNested(json, now)) {
                publish(now)
            } else {
                diagRaw("收到回调但 bizType=$biz 且无 datas：keys=${json.keys().asSequence().take(8).joinToString(",")} 内容=${text.take(100)}")
            }
            return
        }
        // 骑行首帧采样：记录 type 分布和一个 type4 的字段，便于确认 102 结构是否真一致
        if (biz == 102 && !diagWalkSampleDone) {
            diagWalkSampleDone = true
            val sampleTypes = ArrayList<String>()
            var guideKeys = ""
            for (k in 0 until items.length()) {
                val it = items.optJSONObject(k) ?: continue
                val t = it.optInt("type", -1)
                sampleTypes += t.toString()
                if (t == 4 && guideKeys.isEmpty()) {
                    val d = it.opt("data") as? JSONObject
                        ?: (it.opt("data") as? String)?.let { raw -> objValue(raw) }
                    if (d != null) guideKeys = d.keys().asSequence().take(14).joinToString(",")
                }
            }
            Diag.log("导航原始", "骑行 bizType=102 首帧 type=[${sampleTypes.joinToString(",")}] type4字段=[$guideKeys]")
        }
        var seenTypes = ""
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val type = item.optInt("type", -1)
            seenTypes += "$type,"
            val data = item.opt("data") as? JSONObject
                ?: (item.opt("data") as? String)?.let { objValue(it) }
            when (type) {
                4 -> changed = (if (known) acceptGuide(data, now) else acceptNested(data, now)) || changed
                5 -> if (known) changed = acceptManeuver(data, now) || changed
                14 -> Log.d(TAG, "车道事件 lanes=${data?.optInt("laneCount", 0)}")
                100 -> if (known) changed = endGuide(false, now) || changed
                200 -> if (known) changed = endGuide(data?.optBoolean("isArrived", false) == true, now) || changed
                else -> {
                    // 旁路帧(data 为 null 或非对象)不能裸调 toString()，否则 NPE 崩溃
                    val rawData = item.opt("data")
                    val full = data?.toString() ?: rawData?.toString()
                    // 骑行/步行结构化信息可能藏在 type=21 的 reportNaviData.navi_structured_info 里
                    val nested = acceptNested(data, now)
                    if (nested) {
                        changed = true
                    } else {
                        if (!diagWalkStructSampleDone && full != null && full.contains("navi_structured_info")) {
                            diagWalkStructSampleDone = true
                            Diag.log("导航原始", "骑步行结构化帧 type=$type 全文：${full.take(650)}")
                        }
                        diagRaw("未识别的 type=$type，data=${full?.take(100) ?: "无data字段"}")
                    }
                }
            }
        }
        lastBiz = "biz=$biz types=[$seenTypes]"
        if (!changed && seenTypes.isNotBlank() && !known) {
            diagRaw("bizType=$biz 收到 type=[$seenTypes] 但未解析出引导（未知业务类型）")
        }
        if (changed) publish(now)
    }

    /** 协议/格式异常日志节流：首 5 条全记，之后每 30s 一条，避免刷爆 160 行缓冲 */
    private fun diagRaw(msg: String) {
        val now = SystemClock.elapsedRealtime()
        diagRawCount++
        if (diagRawCount <= 5 || now - lastDiagRawAt > 30_000L) {
            lastDiagRawAt = now
            if (diagPhase != "收到数据") diagPhase = "收到原始帧(待解析)"
            Diag.log("导航原始", "#$diagRawCount $msg")
        }
    }

    private fun acceptGuide(data: JSONObject?, now: Long): Boolean {
        if (data == null) return false
        frameCount++
        lastFrameAt = now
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
        // 收帧日志节流：首帧、转向变化、或每 15s 一条，避免刷爆诊断缓冲
        if (frameCount == 1 || id != lastDiagManeuver || now - lastDiagFrameAt > 15_000L) {
            lastDiagFrameAt = now
            lastDiagManeuver = id
            diag(
                "收到数据",
                "第 $frameCount 帧 type4: 转向=${id?.let { maneuvers[it] } ?: "未知"}($id) " +
                    "段距=${seg ?: "-"}m 剩余=${remain ?: "-"}m/${sec ?: "-"}s 路名=${next.ifEmpty { cur }}",
            )
        }
        return true
    }

    /**
     * 通用结构化引导解析：兼容高德不同业务类型/版本的字段命名（驼峰与下划线都认）。
     * 步行 bizType=101 的 message 对象、type=4 的 data、type=21 的 reportNaviData.navi_structured_info
     * 都可以喂进来；只识别出「转向 / 段距 / 剩余 / 路名」里至少一个才生效，避免误解析无关 JSON。
     */
    private fun acceptNested(root: JSONObject?, now: Long, tag: String = "引导", state: Int = 1): Boolean {
        if (root == null) return false
        val target = findStructured(root) ?: root
        val map = flatten(target)
        if (map.keys.none { it in GUIDE_KEYS }) return false

        val id = numOf(
            map,
            "curmaneuverid", "cur_maneuver_id", "maneuverid", "maneuver_id", "cross_maneuver_id",
        ) ?: numOf(map, "icon")
        val seg = numOf(
            map,
            "segmentremaindist", "segment_remain_dist", "remain_length",
            "segment_distance", "segment_remain_distance", "segmentdist",
        )
        val remain = numOf(
            map,
            "routeremaindist", "route_remain_dist", "remain_dist",
            "route_distance", "remaindistance",
        )
        val sec = numOf(
            map,
            "routeremaintime", "route_remain_time", "remain_time",
            "remaintime", "remain_seconds",
        )
        val next = strOf(map, "nextroutename", "next_route_name", "nextroadname", "road_name")
        val cur = strOf(map, "curroutename", "cur_route_name", "curroadname")

        // 全空过渡帧：不动 guide、不 publish，避免卡片闪成「未知 / - / -」
        if (id == null && seg == null && remain == null && sec == null && next.isBlank()) {
            return false
        }
        applyGuide(id, seg, remain, sec, cur, next, state, now, tag)
        return true
    }

    private fun acceptWalkGuide(msg: JSONObject, now: Long): Boolean {
        val st = msg.optInt("status", 1)
        return acceptNested(msg, now, "步行(101)", if (st == 0) 0 else 1)
    }

    /** 统一落库：缺失字段沿用上一帧有效值，卡片不跳动；带节流日志 */
    private fun applyGuide(
        id: Long?, seg: Long?, remain: Long?, sec: Long?,
        cur: String, next: String, state: Int, now: Long, tag: String,
    ) {
        val prev = guide
        val effId = id?.toInt() ?: prev?.maneuverId
        val effSeg = seg ?: prev?.segmentMeters
        val effRemain = remain ?: prev?.remainMeters
        val effSec = sec ?: prev?.remainSec
        val effNext = next.ifBlank { prev?.nextRoad.orEmpty() }
        val effCur = cur.ifBlank { prev?.curRoad.orEmpty() }

        frameCount++
        lastFrameAt = now
        guide = NavGuide(
            maneuver = effId?.let { maneuvers[it] },
            maneuverId = effId,
            segmentMeters = effSeg,
            remainMeters = effRemain,
            remainSec = effSec,
            curRoad = effCur,
            nextRoad = effNext,
            state = if (state == 0) 0 else 1,
            at = now,
        )
        if (frameCount == 1 || effId != lastDiagManeuver || now - lastDiagFrameAt > 15_000L) {
            lastDiagFrameAt = now
            lastDiagManeuver = effId
            diag(
                "收到数据",
                "$tag 第 $frameCount 帧: 转向=${effId?.let { maneuvers[it] } ?: "未知"}($effId) " +
                    "段距=${effSeg ?: "-"}m 剩余=${effRemain ?: "-"}m/${effSec ?: "-"}s 路名=${effNext.ifBlank { "-" }}",
            )
        }
    }

    /** 递归找 navi_structured_info（对象或字符串）节点；找不到返回 null 交回根对象解析 */
    private fun findStructured(root: JSONObject): JSONObject? {
        val queue = java.util.ArrayDeque<JSONObject>()
        queue.add(root)
        var steps = 0
        while (queue.isNotEmpty() && steps++ < 80) {
            val o = queue.removeFirst()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.opt(k) ?: continue
                val lk = k.lowercase()
                if (lk == "navi_structured_info" || lk == "navistructuredinfo") {
                    when (v) {
                        is JSONObject -> return v
                        is String -> objValue(v)?.let { return it }
                    }
                }
                when (v) {
                    is JSONObject -> queue.add(v)
                    is JSONArray -> for (i in 0 until minOf(v.length(), 8)) {
                        (v.optJSONObject(i))?.let { queue.add(it) }
                    }
                }
            }
        }
        return null
    }

    /** 把 JSON 对象递归摊平成「小写 key -> 值」，深度上限 4，同名取先出现的（外层优先） */
    private fun flatten(obj: JSONObject, depth: Int = 0, out: MutableMap<String, Any> = HashMap()): Map<String, Any> {
        if (depth > 4) return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val lk = k.lowercase()
            val v = obj.opt(k) ?: continue
            if (!out.containsKey(lk)) out[lk] = v
            when (v) {
                is JSONObject -> flatten(v, depth + 1, out)
                is JSONArray -> for (i in 0 until minOf(v.length(), 8)) {
                    (v.opt(i) as? JSONObject)?.let { flatten(it, depth + 1, out) }
                }
            }
        }
        return out
    }

    private fun numOf(map: Map<String, Any>, vararg keys: String): Long? {
        for (k in keys) {
            val v = map[k] ?: continue
            val d = when (v) {
                is Number -> v.toDouble()
                is String -> v.trim().toDoubleOrNull()
                else -> null
            } ?: continue
            if (d.isFinite() && d >= 0) return d.toLong()
        }
        return null
    }

    private fun strOf(map: Map<String, Any>, vararg keys: String): String {
        for (k in keys) {
            val v = map[k] ?: continue
            val s = when (v) {
                is String -> v
                is Number -> v.toString()
                else -> continue
            }
            val cleaned = s.replace('\u0000', ' ').trim()
            if (cleaned.isNotEmpty()) return cleaned.take(60)
        }
        return ""
    }

    private val GUIDE_KEYS = setOf(
        "curmaneuverid", "cur_maneuver_id", "maneuverid", "maneuver_id", "cross_maneuver_id",
        "segmentremaindist", "segment_remain_dist", "remain_length",
        "routeremaindist", "route_remain_dist", "routeremaintime", "route_remain_time",
        "next_route_name", "nextroutename", "navi_structured_info", "navistructuredinfo",
    )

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
        lastDiagManeuver = id
        diag("收到数据", "type5 转向变化: maneuver=$id(${maneuvers[id] ?: "未知"})")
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
        val v = o.opt(key) ?: return null
        val d = when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (!d.isFinite() || d < 0) return null
        return d.toLong()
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
