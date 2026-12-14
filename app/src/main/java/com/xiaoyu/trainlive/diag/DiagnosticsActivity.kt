package com.xiaoyu.trainlive.diag

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.capture.ScreenReaderService
import com.xiaoyu.trainlive.capture.TripNotificationListener
import com.xiaoyu.trainlive.data.SceneSwitch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断页：把「识屏/通知到底抓到没有」摊开来看。
 *
 * 存在的理由很具体：换一台手机（21 Pro）装上后就「没反应」，
 * 而那台机器不在手边、连不上 adb，唯一的信息通道就是这块屏幕。
 * 所以这里不追求好看，只追求三件事：
 *  1. 服务是「设置里开着」还是「真的连着」（被系统冻结时前者仍为真）
 *  2. 12306/智行到底推没推通知、页面上到底读没读到字
 *  3. 读到了但没成行的话，卡在哪一步（号？时间？场景开关？已存在？）
 */
class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var stateView: TextView
    private lateinit var eventView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diag)
        Diag.init(applicationContext)

        stateView = findViewById(R.id.diag_state)
        eventView = findViewById(R.id.diag_events)

        findViewById<Button>(R.id.diag_refresh).setOnClickListener { render() }
        findViewById<Button>(R.id.diag_copy).setOnClickListener { copyAll() }
        findViewById<Button>(R.id.diag_clear).setOnClickListener {
            Diag.clear()
            render()
            toast("已清空")
        }

        render()
    }

    private fun render() {
        stateView.text = buildState()
        val lines = Diag.lines()
        eventView.text = if (lines.isEmpty()) {
            "（暂无记录）\n\n去 12306 打开「本人车票」页停留几秒，或等一条推送，再回来点「刷新」。"
        } else {
            lines.reversed().joinToString("\n")
        }
    }

    private fun buildState(): String {
        val sb = StringBuilder()

        // —— 服务：设置态 vs 真实连接态 ——
        val a11yOn = isA11yEnabledInSettings()
        sb.append(if (ScreenReaderService.connected) "● " else "○ ")
            .append("识屏服务　")
            .append(
                when {
                    ScreenReaderService.connected -> "已连接"
                    a11yOn -> "设置里开着，但服务没连上（可能被冻结）"
                    else -> "未授权"
                },
            ).append('\n')

        val notifOn = isNotifListenerEnabled()
        sb.append(if (TripNotificationListener.connected) "● " else "○ ")
            .append("通知监听　")
            .append(
                when {
                    TripNotificationListener.connected -> "已连接"
                    notifOn -> "设置里开着，但服务没连上"
                    else -> "未授权"
                },
            ).append('\n')

        val cal = checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        sb.append(if (cal) "● " else "○ ").append("日历权限　")
            .append(if (cal) "已授权" else "未授权（不影响识屏抓拍）").append('\n')

        val kinds = SceneSwitch.all(this).filter { it.value }.keys.map { it.label }
        sb.append(if (kinds.isNotEmpty()) "● " else "○ ").append("提醒场景　")
            .append(kinds.joinToString(" / ").ifBlank { "全部关闭（抓到了也会被拦）" }).append('\n')

        // —— 最近一次读屏 ——
        val at = ScreenReaderService.lastEventAt
        sb.append(if (at > 0) "● " else "○ ").append("最近读屏　")
            .append(if (at > 0) "${ago(at)} · ${ScreenReaderService.lastActivePkg}" else "还没有过")
            .append('\n')

        // —— 见过哪些包推通知 ——
        val pkgs = Diag.packages()
        val likely = pkgs.filter { suspect(it) }
        sb.append("● 推过通知的包　").append(pkgs.size).append(" 个")
        if (likely.isNotEmpty()) {
            sb.append("\n　可能与出行相关：").append(likely.joinToString("、"))
        }
        sb.append('\n')

        // —— 已装的票务 App（白名单是否对得上） ——
        val pm = packageManager
        val wanted = listOf(
            "com.MobileTicket" to "铁路12306",
            "com.yipiao" to "智行",
            "com.gtgj" to "高铁管家",
            "com.umetrip.android.msky.app" to "航旅纵横",
        )
        val installed = wanted.mapNotNull { (p, name) ->
            val ok = runCatching { pm.getPackageInfo(p, 0) }.isSuccess
            if (ok) "$name($p)" else null
        }
        sb.append("● 已装票务 App　").append(installed.joinToString("、").ifBlank { "一个都没装" }).append('\n')

        // —— 版本 ——
        val vn = runCatching {
            pm.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?")
        sb.append("● 版本　").append(vn).append("（").append(packageName).append("）")

        return sb.toString()
    }

    /** 可能是出行类 App 的包名（用户换 ROM 后 12306 包名不一定一样，先粗筛） */
    private fun suspect(pkg: String): Boolean {
        val k = pkg.lowercase()
        return listOf("ticket", "rail", "train", "12306", "yipiao", "gtgj", "umetrip", "ctrip", "qunar", "mms", "sms")
            .any { k.contains(it) }
    }

    private fun ago(at: Long): String {
        val d = System.currentTimeMillis() - at
        return when {
            d < 60_000 -> "${d / 1000} 秒前"
            d < 3600_000 -> "${d / 60_000} 分钟前"
            else -> SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(at))
        }
    }

    private fun isA11yEnabledInSettings(): Boolean {
        val am = getSystemService(AccessibilityManager::class.java) ?: return false
        val cn = ComponentName(this, ScreenReaderService::class.java)
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.name == cn.className }
    }

    private fun isNotifListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        val cn = ComponentName(this, TripNotificationListener::class.java)
        return flat.split(":").any { it.contains(cn.className) }
    }

    private fun copyAll() {
        val text = buildState() + "\n\n—— 记录 ——\n" + Diag.dump()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TrainLive 诊断", text))
        toast("已复制 ${text.length} 字，粘贴发我即可")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, DiagnosticsActivity::class.java))
        }
    }
}
