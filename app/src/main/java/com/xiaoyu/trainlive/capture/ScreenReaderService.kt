package com.xiaoyu.trainlive.capture

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.TripLiveState
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.data.TripStore
import com.xiaoyu.trainlive.diag.Diag
import com.xiaoyu.trainlive.scheduler.TripAlarmScheduler
import com.xiaoyu.trainlive.util.LiveTextParser

/**
 * ★ 识屏核心：无障碍读屏服务。
 *
 * 不截图、不调 AI、零 Key —— 识屏全程在本地完成，不把界面文字发到任何地方。
 * 直接读订票 App（智行/12306/高铁管家等）界面上的文字节点，
 * 配置里已用 packageNames 限定只监听这些 App。
 *
 * 两类输出：
 *  1. 动态状态（检票口/晚点/状态）→ TripStore
 *  2. 订单页的完整行程（车次+时间+站名）→ 存本地，并重排闹钟
 *
 * 每个失败点都写一条 [Diag]：别的机器上「没反应」时，只能靠这些记录定位。
 */
class ScreenReaderService : AccessibilityService() {

    private var lastKey: String = ""
    private var lastSkip: Int = 0
    private var lastProcessAt: Long = 0L
    private var quietKey: String = ""
    private var quietAt: Long = 0L

    /** 同一种「读不到」的日志 3 秒内只记一次，别把诊断环刷满 */
    private fun noteQuietly(key: String, msg: String) {
        val now = System.currentTimeMillis()
        if (key == quietKey && now - quietAt < 3000L) return
        quietKey = key
        quietAt = now
        Diag.log("读屏", msg)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            -> Unit
            else -> return
        }

        val evtPkg = event.packageName?.toString().orEmpty()
        // 自己的界面不读：实况卡片/行程列表里的「检票口 —」「座位 03 车 15D」会被解析成假状态
        if (evtPkg == packageName) return
        lastEventAt = System.currentTimeMillis()

        // 12306 首页/列表页动画会每秒抛上百个「内容变化」事件，每个都遍历一遍整棵树太耗电，
        // 内容变化限到 400ms 一次；窗口切换不限制
        val now = System.currentTimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastProcessAt < 400L) return
        lastProcessAt = now

        // 收集所有「应用窗口」的文字（flags 里有 flagRetrieveInteractiveWindows 才拿得到）。
        // 只用 rootInActiveWindow 在 12306 上实测只读到 70 字（全是底部页签），
        // 页面主体在另一个窗口里 —— 所以把所有应用窗口都并进来。
        val sb = StringBuilder()
        val winInfo = StringBuilder()
        var winCount = 0
        var firstPkg = ""
        val allowedPkgs = serviceInfo?.packageNames?.map { it.toString() }?.filter { it.isNotBlank() }.orEmpty()
        runCatching {
            windows?.forEach { w ->
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@forEach
                val r = w.root ?: return@forEach
                val p = r.packageName?.toString().orEmpty()
                // 只并入选中的票务 App 窗口；切 App 时 Launcher 也在窗口列表里，并进来只会添乱
                if (p == packageName) return@forEach
                if (allowedPkgs.isNotEmpty() && p !in allowedPkgs) return@forEach
                if (firstPkg.isBlank()) firstPkg = p
                val before = sb.length
                collectText(r, sb, 0)
                winInfo.append(p.substringAfterLast('.')).append(':').append(sb.length - before).append("字 ")
                winCount++
            }
        }
        // 窗口 API 拿不到时回落（某些 ROM 上 windows 为空）
        if (sb.isBlank()) {
            val root = rootInActiveWindow
            if (root == null) {
                noteQuietly("null#$evtPkg#$type", "$evtPkg 事件${typeName(type)}，但 rootInActiveWindow=null，读不到节点")
                return
            }
            val before = sb.length
            collectText(root, sb, 0)
            winInfo.append(root.packageName?.toString().orEmpty().substringAfterLast('.')).append(':').append(sb.length - before).append("字 ")
            winCount = 1
        }

        val rootPkg = firstPkg.ifBlank { evtPkg }
        val content = sb.toString()
        if (content.isBlank()) {
            noteQuietly("blank#$rootPkg#$type", "$rootPkg 事件${typeName(type)}，节点文字为空（页面可能是 WebView/自绘，无障碍读不到）")
            return
        }

        // 页面持续重绘会连着抛同样内容的事件，重复记会把有用的记录挤掉
        val key = rootPkg + "#" + content.hashCode()
        if (key == lastKey) {
            lastSkip++
            return
        }
        if (lastSkip > 0) {
            Diag.log("读屏", "（上一条相同内容另有 $lastSkip 次，已省略）")
            lastSkip = 0
        }
        lastKey = key
        lastActivePkg = rootPkg
        lastText = content
        lastTextAt = System.currentTimeMillis()

        Diag.log(
            "读屏",
            "$rootPkg 事件${typeName(type)}，${winCount} 个窗口[${winInfo.toString().trim()}]共 ${content.length} 字：${content.take(280)}",
        )

        // 1) 动态状态（受场景开关控制）。
        // 列表页（12306「本人车票」一屏好几趟）不能整页拿去判状态：
        // 旧票里的「已出站」会把还没发车的 G2482 判成已发车，座位/检票口也会串到别的车次上。
        val codes = LiveTextParser.distinctCodes(content)
        if (codes.size > 1) {
            Diag.log("读屏", "列表页（${codes.size} 个号：${codes.take(6).joinToString("/")}），只抓行程不判状态")
        } else {
            val state: TripLiveState? = LiveTextParser.parse(content, SOURCE)
            if (state != null) {
                if (SceneSwitch.isEnabled(state.kind, this)) {
                    TripStore.putLiveState(state)
                    Diag.log("读屏", "状态→${state.kind} ${state.trainNo} ${state.status.label} gate=${state.gate} seat=${state.seat}")
                    Log.d(TAG, "读屏动态: ${state.kind} ${state.trainNo} ${state.status.label} gate=${state.gate}")
                } else {
                    Diag.log("读屏", "状态被拦：场景 ${state.kind.label} 已关闭")
                }
            } else {
                Diag.log("读屏", "状态解析：未识别到车次/航班号")
            }
        }

        // 2) 完整行程抓拍：订单页有车次+时间就存本地，并触发重排闹钟
        val trip = LiveTextParser.parseFullTrip(content, SOURCE)
        if (trip == null) {
            Diag.log("读屏", "行程解析：没拼出完整行程（缺车次/时间/站名）")
            return
        }
        if (!SceneSwitch.isEnabled(trip.kind, this)) {
            Diag.log("读屏", "行程被拦：场景 ${trip.kind.label} 已关闭")
            return
        }
        val added = TripPrefs.addCapturedTrip(trip, this)
        Diag.log(
            "读屏",
            if (added) {
                "行程→新增 ${trip.kind} ${trip.trainNo} ${trip.fromStation}→${trip.toStation} @${fmtTime(trip.departAt)} seat=${trip.seat}"
            } else {
                "行程→已存在（同车次同时刻），跳过 ${trip.trainNo} @${fmtTime(trip.departAt)}"
            },
        )
        if (added) {
            Log.d(TAG, "抓拍新行程 ${trip.kind} ${trip.trainNo} @${trip.departAt}，重排闹钟")
            TripAlarmScheduler.rescheduleAll(applicationContext)
        }
    }

    private fun typeName(type: Int): String = when (type) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "窗口切换"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "内容变化"
        else -> type.toString()
    }

    private fun fmtTime(ms: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(ms))

    /** 递归收集节点文字（含 contentDescription，覆盖图片按钮上的文字），限制深度防卡 */
    private fun collectText(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (node == null || depth > MAX_DEPTH || sb.length > MAX_CHARS) return
        // 有些图片控件的文字是 base64 图源（如 G0mBEAAAAAElFTkSuQmCC），不能当界面文字用
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() && !isJunk(it) }
            ?.let { sb.append(it).append(' ') }
        node.contentDescription?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() && !isJunk(it) }
            ?.let { sb.append(it).append(' ') }
        val count = node.childCount
        for (i in 0 until count) collectText(node.getChild(i), sb, depth + 1)
    }

    /**
     * 把当前屏幕的节点树逐层打到 logcat（仅 debug 注入通道调用）。
     * 用来查「为什么 WebView/H5 里的票面文字读不到」这类问题。
     */
    internal fun dumpActiveTree(): String {
        val sb = StringBuilder()
        val ws = runCatching { windows }.getOrNull().orEmpty()
        sb.append("windows=").append(ws.size).append(' ').append(ws.map { it.type }.joinToString(",")).append('\n')
        ws.forEachIndexed { wi, w ->
            val r = runCatching { w.root }.getOrNull()
            sb.append("window#").append(wi).append(" type=").append(w.type)
                .append(" root=").append(r?.javaClass?.simpleName).append('\n')
            if (r != null) dumpNode(r, sb, 1)
        }
        val active = runCatching { rootInActiveWindow }.getOrNull()
        sb.append("activeRoot=").append(active?.packageName).append(' ').append(active?.childCount).append('\n')
        if (active != null) {
            val before = sb.length
            dumpNode(active, sb, 1)
            sb.append("（activeRoot 树共 ").append(sb.length - before).append(" 字符）\n")
        }
        return sb.toString()
    }

    private fun dumpNode(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        if (depth > 40) return
        val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
        val t = node.text?.toString()?.replace("\n", " ").orEmpty()
        val cd = node.contentDescription?.toString()?.replace("\n", " ").orEmpty()
        val kids = node.childCount
        var nullKids = 0
        val children = ArrayList<AccessibilityNodeInfo?>(kids)
        for (i in 0 until kids) {
            val c = runCatching { node.getChild(i) }.getOrNull()
            children.add(c)
            if (c == null) nullKids++
        }
        sb.append("  ".repeat(depth)).append(cls)
            .append(" kids=").append(kids)
        if (nullKids > 0) sb.append(" nullKids=").append(nullKids)
        sb.append(" imp=").append(node.isImportantForAccessibility)
            .append(" vis=").append(node.isVisibleToUser)
            .append(" click=").append(node.isClickable)
        if (t.isNotBlank()) sb.append(" T=").append(t.take(40))
        if (cd.isNotBlank()) sb.append(" D=").append(cd.take(40))
        sb.append('\n')
        for (c in children) if (c != null) dumpNode(c, sb, depth + 1)
    }

    override fun onInterrupt() {
        Diag.log("服务", "无障碍读屏被中断")
        Log.w(TAG, "无障碍读屏服务被中断")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        instance = this
        Diag.init(applicationContext)
        TripStore.init(applicationContext)
        val pkgs = serviceInfo?.packageNames?.joinToString(",").orEmpty()
        Diag.log("服务", "无障碍读屏已连接；监听包名=${pkgs.ifBlank { "（未配置，全部）" }}")
        Log.d(TAG, "无障碍读屏服务已连接（智行/12306/高铁管家等）")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        instance = null
        Diag.log("服务", "无障碍读屏被系统解绑（可能是被冻结/回收，或用户关闭）")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        instance = null
        Diag.log("服务", "无障碍读屏服务销毁")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenReader"
        private const val SOURCE = "screen"
        private const val MAX_DEPTH = 40
        private const val MAX_CHARS = 6000

        /** 图片控件泄露出来的 base64 文本（长串无空格字母数字），过滤掉 */
        private val JUNK_TEXT_REGEX = Regex("^[A-Za-z0-9+/]{12,}={0,2}$")

        private fun isJunk(s: String): Boolean =
            JUNK_TEXT_REGEX.matches(s) && (s.any { it.isLowerCase() } || s.contains('=') || s.contains('+'))

        /** 仅 debug 注入通道用来调用 [dumpActiveTree] */
        @Volatile
        internal var instance: ScreenReaderService? = null

        /** 服务是否真的被系统绑定着（和「设置里开着」不是一回事，被冻结时这里会是 false） */
        @Volatile
        var connected: Boolean = false
            private set

        @Volatile
        var lastEventAt: Long = 0L
            private set

        @Volatile
        var lastActivePkg: String = ""
            private set

        @Volatile
        var lastTextAt: Long = 0L
            private set

        /** 最近一次读到的整页文字，诊断页可直接看 */
        @Volatile
        var lastText: String = ""
            private set
    }
}
