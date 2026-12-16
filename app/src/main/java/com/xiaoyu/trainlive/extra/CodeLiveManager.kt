package com.xiaoyu.trainlive.extra

import android.app.Notification
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log
import android.widget.Toast
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.diag.Diag

/**
 * 验证码 / 取件码实况（通知 id 3004）。
 *
 * 任意 App 的通知里出现「验证码 / 取件码」+ 码就出实况：大字展示、点按复制。
 * 验证码 5 分钟后自动收卡，取件码 30 分钟（取件码有效期长一些）。
 */
object CodeLiveManager {
    private const val TAG = "CodeLive"
    const val NOTIFICATION_ID = 3004
    private const val ACCENT_VERIFY = 0xFF0E9F6E.toInt()
    private const val ACCENT_PICKUP = 0xFFEF6C00.toInt()
    private const val VERIFY_TTL_MS = 5 * 60_000L
    private const val PICKUP_TTL_MS = 30 * 60_000L

    // 方案 B「iOS 分栏」配色（与设计稿 code-live-ui.html 一致）
    private const val L_INK = 0xFF16181C.toInt()
    private const val L_SUB = 0xFF5A6068.toInt()
    private const val L_LINE = 0xFFE5E8ED.toInt()
    private const val L_SOFT_VERIFY = 0xFFE7F6EF.toInt()
    private const val L_SOFT_PICKUP = 0xFFFFF1E1.toInt()
    private const val D_INK = 0xFFF2F5F9.toInt()
    private const val D_TOP = 0xFF8FA0B5.toInt()
    private const val D_BOTTOM = 0xFF9EABBD.toInt()
    private const val D_BOLD = 0xFFEAF0F8.toInt()
    private const val D_LINE = 0x1FFFFFFF
    private const val D_SOFT_VERIFY = 0x380E9F6E
    private const val D_SOFT_PICKUP = 0x38EF6C00
    private const val D_COPY_VERIFY = 0xFF3DDC97.toInt()
    private const val D_COPY_PICKUP = 0xFFFFB066.toInt()
    private const val D_CAP_VERIFY = 0xE60E9F6E.toInt()
    private const val D_CAP_PICKUP = 0xE6EF6C00.toInt()

    private val main = Handler(Looper.getMainLooper())
    private var capsule: ExtraLiveCapsule? = null
    private var currentCode = ""
    private var currentLabel = ""
    private var currentCodes: List<String> = emptyList()
    private var currentPickup = false
    private var lastSig: String? = null
    private var hideTask: Runnable? = null

    fun onNotification(context: Context, sbn: StatusBarNotification) {
        if (!ExtraSwitch.isEnabled(context, ExtraFeature.CODE)) return
        val pkg = sbn.packageName ?: return
        if (pkg == context.packageName) return
        if (pkg == "android" || pkg == "com.android.systemui") return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val text = FlymeLive.fullText(n)
        if (text.isBlank()) return
        val hit = CodeParser.detectAll(text) ?: return
        val source = FlymeLive.appLabel(context, pkg)
        show(context, hit, source)
    }

    private fun show(ctx: Context, hit: CodeParser.Hit, source: String) {
        val c = ctx.applicationContext
        val accent = if (hit.pickup) ACCENT_PICKUP else ACCENT_VERIFY
        val cap = capsule ?: ExtraLiveCapsule(
            c,
            NOTIFICATION_ID,
            "code_live_channel",
            "验证码实况",
            "短信 / 聊天里的验证码与取件码大字号展示，点按复制",
            "code_live_quiet",
            R.drawable.ic_live_code,
            accent,
        ).also { capsule = it }

        // 复制时把所有码一并写入剪贴板，多个用换行分隔，方便逐条取件。
        currentCode = hit.codes.joinToString("\n")
        currentCodes = hit.codes
        currentLabel = hit.label
        currentPickup = hit.pickup
        val sig = "${hit.codes.joinToString(",")}|${hit.label}|$source"
        if (sig == lastSig && cap != null) return
        lastSig = sig

        val click = PendingIntent.getBroadcast(
            c,
            NOTIFICATION_ID,
            Intent(c, CodeCopyReceiver::class.java).setAction(CodeCopyReceiver.ACTION_COPY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val iconRes = if (hit.pickup) R.drawable.ic_code_box else R.drawable.ic_code_lock
        val validityText = if (hit.pickup) "30 分钟内有效" else "5 分钟内有效"
        val hintTail = if (hit.count > 1) "复制全部${hit.label}" else if (hit.pickup) "复制取件码" else "复制验证码"
        val labelText = if (hit.count > 1) "${hit.label} ×${hit.count} · 来自 $source" else "${hit.label} · 来自 $source"

        cap.show(
            signature = sig,
            bigLayout = R.layout.live_code_card,
            title = "${hit.label} ${hit.code}",
            text = labelText,
            capsuleText = hit.code,
            capsuleIcon = ExtraIcons.render(c, iconRes, Color.WHITE, FlymeLive.dp(c, 18)),
            smallText = "${hit.label} ${hit.code}",
            click = click,
            accentColor = accent,
            nightCapsuleBg = if (hit.pickup) D_CAP_PICKUP else D_CAP_VERIFY,
        ) { rv, night ->
            val ink = if (night) D_INK else L_INK
            val topSub = if (night) D_TOP else L_SUB
            val bottomSub = if (night) D_BOTTOM else L_SUB
            val boldBottom = if (night) D_BOLD else L_INK
            val line = if (night) D_LINE else L_LINE
            val soft = when {
                hit.pickup -> if (night) D_SOFT_PICKUP else L_SOFT_PICKUP
                else -> if (night) D_SOFT_VERIFY else L_SOFT_VERIFY
            }
            val copyIcon = when {
                hit.pickup -> if (night) D_COPY_PICKUP else ACCENT_PICKUP
                else -> if (night) D_COPY_VERIFY else ACCENT_VERIFY
            }
            // 顶栏：彩色小方标 +「验证码 · 来源」+ 右侧有效期
            rv.setImageViewBitmap(
                R.id.code_badge,
                ExtraIcons.renderBoxed(c, iconRes, Color.WHITE, accent, FlymeLive.dp(c, 14), FlymeLive.dp(c, 4).toFloat(), 0.66f),
            )
            rv.setTextViewText(R.id.code_label, labelText)
            rv.setTextColor(R.id.code_label, topSub)
            rv.setTextViewText(R.id.code_validity, validityText)
            rv.setTextColor(R.id.code_validity, topSub)
            // 中间：超粗大字码 + 右侧浅色圆角方块里的复制图标
            rv.setTextViewText(R.id.code_value, hit.code)
            rv.setTextColor(R.id.code_value, ink)
            rv.setImageViewBitmap(
                R.id.code_copy,
                ExtraIcons.renderBoxed(c, R.drawable.ic_code_copy, copyIcon, soft, FlymeLive.dp(c, 42), FlymeLive.dp(c, 12).toFloat(), 0.48f),
            )
            // 其余取件码：主码之外的码在磨砂标签里逐行列出（如菜鸟驿站一次多个包裹）
            if (hit.count > 1) {
                val extras = hit.codes.drop(1)
                val extraText = extras.joinToString("　　") { "· $it" }
                rv.setViewVisibility(R.id.code_extra_row, android.view.View.VISIBLE)
                rv.setTextViewText(R.id.code_extra_tag, extraText)
                rv.setTextColor(R.id.code_extra_tag, boldBottom)
            } else {
                rv.setViewVisibility(R.id.code_extra_row, android.view.View.GONE)
            }
            // 底栏细线 +「点按任意位置 复制验证码/取件码」
            rv.setInt(R.id.code_divider, "setBackgroundColor", line)
            rv.setTextViewText(R.id.code_hint_tap, "点按任意位置")
            rv.setTextColor(R.id.code_hint_tap, boldBottom)
            rv.setTextViewText(R.id.code_hint, hintTail)
            rv.setTextColor(R.id.code_hint, bottomSub)
        }

        hideTask?.let { main.removeCallbacks(it) }
        val ttl = if (hit.pickup) PICKUP_TTL_MS else VERIFY_TTL_MS
        val task = Runnable {
            if (currentCode == hit.code) cancel(c)
        }
        hideTask = task
        main.postDelayed(task, ttl)
        Diag.log("实况", "验证码/取件码：${hit.label} ${hit.codes.joinToString(",")} 来自 $source")
        Log.d(TAG, "识别到 ${hit.label} ${hit.codes.joinToString(",")} 来自 $source")
    }

    /** 点按卡片：把当前码写到剪贴板。Android 10+ 后台写剪贴板可能被系统拦，失败就提示用户。 */
    fun copyCurrent(context: Context) {
        val code = currentCode
        if (code.isBlank()) return
        val label = currentLabel.ifBlank { "验证码" }
        val ok = runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, code))
        }.isSuccess
        val what = if (currentCodes.size > 1) "${currentCodes.size} 个$label" else "$label $code"
        Toast.makeText(
            context,
            if (ok) "已复制$what" else "复制失败，请手动记下 $code",
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun onSwitchOff(context: Context) {
        cancel(context.applicationContext)
    }

    fun cancel(ctx: Context) {
        hideTask?.let { main.removeCallbacks(it) }
        hideTask = null
        capsule?.cancel()
        lastSig = null
        currentCode = ""
        currentLabel = ""
        currentCodes = emptyList()
    }
}
