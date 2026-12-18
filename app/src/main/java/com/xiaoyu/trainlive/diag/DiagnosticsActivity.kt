package com.xiaoyu.trainlive.diag

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.archive.ArchiveActivity
import com.xiaoyu.trainlive.backup.BackupActivity
import com.xiaoyu.trainlive.capture.ScreenReaderService
import com.xiaoyu.trainlive.capture.TripNotificationListener
import com.xiaoyu.trainlive.data.SceneSwitch
import com.xiaoyu.trainlive.data.TripPrefs
import com.xiaoyu.trainlive.nav.AmapLink
import com.xiaoyu.trainlive.nav.NavLiveManager
import com.xiaoyu.trainlive.nav.NavSwitch
import java.io.File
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
 *
 * 入口是隐藏的：关于页双击版本号才进得来（见 MainActivity），
 * 普通用户不会看到「诊断」按钮。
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
        findViewById<Button>(R.id.diag_save).setOnClickListener { saveLog() }
        findViewById<Button>(R.id.diag_share).setOnClickListener { shareLog() }
        findViewById<Button>(R.id.diag_github).setOnClickListener { submitIssue() }
        findViewById<Button>(R.id.diag_archive).setOnClickListener { ArchiveActivity.start(this) }
        findViewById<Button>(R.id.diag_backup).setOnClickListener { BackupActivity.start(this) }
        findViewById<Button>(R.id.diag_purge).setOnClickListener { confirmPurge() }
        findViewById<Button>(R.id.diag_restore).setOnClickListener { doRestore() }
        findViewById<TextView>(R.id.diag_clear).setOnClickListener {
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
            .append(if (cal) "已授权" else "未授权（日历票/建卡会缺失）").append('\n')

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

        // —— 高德导航链路（定位「只显示兜底文字」卡在哪一步）——
        val navOn = NavSwitch.isEnabled(this)
        sb.append(if (navOn) "● " else "○ ").append("高德导航开关　")
            .append(if (navOn) "已开启" else "关闭（开启后才会取数）").append('\n')
        sb.append(if (NavLiveManager.isRunning()) "● " else "○ ").append("导航实况　")
            .append(if (NavLiveManager.isRunning()) "运行中" else "未运行（需高德正在导航）").append('\n')
        if (navOn) {
            val snap = AmapLink.diagSnapshot()
            snap.lineSequence().forEachIndexed { idx, line ->
                sb.append(if (idx == 0) "　↳ " else "　  ").append(line).append('\n')
            }
        }

        // —— 版本 ——
        val vn = runCatching {
            pm.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?")
        sb.append("● 版本　").append(vn).append("（").append(packageName).append("）")

        return sb.toString()
    }

    /** 完整诊断报告：设备信息 + 运行状态 + 抓取记录（新的在上） */
    private fun buildReport(): String {
        val pm = packageManager
        val pkg = runCatching { pm.getPackageInfo(packageName, 0) }.getOrNull()
        val verName = pkg?.versionName ?: "?"
        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkg?.longVersionCode ?: 0L
        } else {
            @Suppress("DEPRECATION")
            (pkg?.versionCode ?: 0).toLong()
        }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())

        val sb = StringBuilder()
        sb.append("TrainLive 诊断报告\n")
        sb.append("时间：").append(time).append('\n')
        sb.append("版本：v").append(verName).append(" (").append(verCode).append(")\n")
        sb.append("设备：").append(Build.BRAND).append(' ').append(Build.MODEL)
            .append(" / Android ").append(Build.VERSION.RELEASE)
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("ROM：").append(Build.DISPLAY).append('\n')
        sb.append('\n')
        sb.append("—— 运行状态 ——\n").append(buildState()).append('\n')
        sb.append('\n')
        sb.append("—— 抓取记录（新的在上）——\n")
        val lines = Diag.lines()
        sb.append(if (lines.isEmpty()) "（暂无记录）" else lines.reversed().joinToString("\n"))
        return sb.toString()
    }

    /** 写入剪贴板，返回字数 */
    private fun copyToClipboard(text: String, label: String): Int {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        return text.length
    }

    private fun copyAll() {
        val n = copyToClipboard(buildReport(), "TrainLive 诊断")
        toast("已复制 $n 字，粘贴发我即可")
    }

    /** 保存到「下载/TrainLive/」；Android 10 以下退回到应用私有目录（无需存储权限） */
    private fun saveLog() {
        val text = buildReport()
        val name = "TrainLive-diag-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())}.txt"
        val where = runCatching { writeLogFile(name, text) }.getOrNull()
        if (where != null) {
            toast("已保存到 $where")
        } else {
            toast("保存失败，可改用「分享日志」")
        }
    }

    private fun writeLogFile(name: String, text: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/TrainLive")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建文件")
            resolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                ?: error("无法写入文件")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "下载/TrainLive/$name"
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
        val f = File(dir, name)
        f.writeText(text, Charsets.UTF_8)
        return f.absolutePath
    }

    /** 走系统分享面板把日志文件发给别人（微信 / 邮件 / 文件管理等） */
    private fun shareLog() {
        val text = buildReport()
        runCatching {
            val dir = File(cacheDir, "diag").apply { mkdirs() }
            val f = File(dir, "TrainLive-diag.txt")
            f.writeText(text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "TrainLive 诊断日志")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享诊断日志"))
        }.onFailure { toast("分享失败：${it.message ?: "未知错误"}") }
    }

    /**
     * 提交到 Gitee Issue。
     *
     * 没有 OAuth/Token，App 不能替用户直接建 Issue；走浏览器新建页，
     * 标题和正文用 query 参数预填。URL 长度有限（中文转义后 9 字节/字），
     * 所以正文塞不下时截断，同时把完整报告放进剪贴板，让用户全选粘贴覆盖。
     */
    private fun submitIssue() {
        val report = buildReport()
        val ver = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?")
        val title = "抓取异常反馈 · v$ver"
        val header = "### 问题描述\n（在这里写一下当时在做什么、哪个 App、期望识别出什么）\n\n### 诊断日志\n"
        val body = fitForUrl(header + report, budget = 5200)
        val truncated = body.length < header.length + report.length

        copyToClipboard(report, "TrainLive 诊断")
        val url = Uri.parse(ISSUES_NEW_URL).buildUpon()
            // Gitee 的表单参数是 Rails 风格的 issue[title] / issue[body]
            .appendQueryParameter("issue[title]", title)
            .appendQueryParameter("issue[body]", body)
            .build()

        val msg = if (truncated) {
            "将打开浏览器新建 Issue。\n\n完整日志（${report.length} 字）已复制到剪贴板；日志较长，网页正文只预填了开头一段，打开后全选粘贴覆盖即可。"
        } else {
            "将打开浏览器新建 Issue，标题和诊断日志已预填。\n\n请在「问题描述」里补充几句当时的情况。完整日志也已复制到剪贴板备用。"
        }
        AlertDialog.Builder(this)
            .setTitle("提交到 Gitee Issue")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("打开") { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    .onFailure { toast("没有可用的浏览器，日志已在剪贴板") }
            }
            .show()
    }

    /** 按 URL 编码后的长度裁切，保证塞得进浏览器地址栏 */
    private fun fitForUrl(text: String, budget: Int): String {
        if (Uri.encode(text).length <= budget) return text
        val note = "\n\n…（日志过长已截断，完整日志已在剪贴板，粘贴替换即可）"
        val limit = budget - Uri.encode(note).length
        val sb = StringBuilder()
        for (line in text.lines()) {
            val next = sb.toString() + line + "\n"
            if (Uri.encode(next).length > limit) break
            sb.append(line).append('\n')
        }
        return sb.toString().trimEnd() + note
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

    /** 手动清理识屏误抓行程：先弹确认，说明保护范围，结果可见、可还原 */
    private fun confirmPurge() {
        val count = TripPrefs.loadCapturedTrips(this).count { t ->
            t.kind.name == "TRAIN" && !t.rawTitle.contains("12306") &&
                kotlin.math.abs(t.eventId) < 100_000_000_000L
        }
        if (count == 0) {
            toast("没有可清理的识屏误抓行程")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清理识屏误抓行程")
            .setMessage(
                "将清理约 $count 条【火车票 + 无12306短信签名 + 非演示】的抓拍行程。\n\n" +
                    "保留：日历票、12306短信票、航班票、你手动改过的票。\n" +
                    "被清的可在下方「还原」按钮恢复。"
            )
            .setPositiveButton("确认清理") { _, _ ->
                val n = TripPrefs.purgeScreenCaptured(this)
                Diag.log("迁移", "手动清理识屏误抓行程 $n 条")
                toast("已清理 $n 条，可点「还原」撤销")
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doRestore() {
        if (!TripPrefs.hasPurgedBackup(this)) {
            toast("没有可还原的备份")
            return
        }
        val n = TripPrefs.restorePurged(this)
        Diag.log("迁移", "还原识屏误抓行程 $n 条")
        toast("已还原 $n 条")
        render()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val ISSUES_NEW_URL = "https://gitee.com/cjmNO1/train-live/issues/new"

        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, DiagnosticsActivity::class.java))
        }
    }
}
