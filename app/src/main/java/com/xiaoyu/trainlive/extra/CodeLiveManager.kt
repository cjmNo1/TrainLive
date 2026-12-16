package com.xiaoyu.trainlive.extra

import android.app.Notification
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
import com.xiaoyu.trainlive.MainActivity
import com.xiaoyu.trainlive.R
import com.xiaoyu.trainlive.data.PickupStore
import com.xiaoyu.trainlive.diag.Diag

/**
 * 验证码 / 取件码实况。两条链路分开：
 *
 * 验证码（通知 id 3004）：大字展示、点按复制、5 分钟自动收卡，一次性的。
 * 取件码（通知 id 3005）：常驻、按批次聚合（PickupStore 持久化）、点「已取件」逐批归档，
 *   全部取完才收卡；重启/杀进程后从 SharedPreferences 恢复。
 *
 * 配色沿用方案 B「iOS 分栏」；取件主题橙 #EF6C00。
 */
object CodeLiveManager {
    private const val TAG = "CodeLive"
    const val NOTIFICATION_ID = 3004              // 验证码（保留原 id）
    private const val PICKUP_NOTIFICATION_ID = 3005    // 取件码常驻卡

    private const val ACCENT_VERIFY = 0xFF0E9F6E.toInt()
    private const val ACCENT_PICKUP = 0xFFEF6C00.toInt()
    private const val VERIFY_TTL_MS = 5 * 60_000L

    // 方案 B「iOS 分栏」配色（与设计稿一致）
    private const val L_INK = 0xFF16181C.toInt()
    private const val L_SUB = 0xFF5A6068.toInt()
    private const val L_LINE = 0xFFE5E8ED.toInt()
    private const val L_SOFT_VERIFY = 0xFFE7F6EF.toInt()
    private const val D_INK = 0xFFF2F5F9.toInt()
    private const val D_TOP = 0xFF8FA0B5.toInt()
    private const val D_BOTTOM = 0xFF9EABBD.toInt()
    private const val D_BOLD = 0xFFEAF0F8.toInt()
    private const val D_LINE = 0x1FFFFFFF
    private const val D_SOFT_VERIFY = 0x380E9F6E
    private const val D_COPY_VERIFY = 0xFF3DDC97.toInt()
    private const val D_CAP_VERIFY = 0xE60E9F6E.toInt()
    private const val D_CAP_PICKUP = 0xE6EF6C00.toInt()

    private val main = Handler(Looper.getMainLooper())

    // ---- 验证码卡状态 ----
    private var verifyCapsule: ExtraLiveCapsule? = null
    private var currentCode = ""
    private var currentLabel = ""
    private var currentCodes: List<String> = emptyList()
    private var lastSig: String? = null
    private var hideTask: Runnable? = null

    // ---- 取件码常驻卡 ----
    private var pickupCapsule: ExtraLiveCapsule? = null
    private var pickupSig: String? = null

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
        if (hit.pickup) onPickup(context, hit, source, text)
        else showVerify(context, hit, source)
    }

    // ==================== 验证码：一次性，5 分钟收卡 ====================

    private fun showVerify(ctx: Context, hit: CodeParser.Hit, source: String) {
        val c = ctx.applicationContext
        val accent = ACCENT_VERIFY
        val cap = verifyCapsule ?: ExtraLiveCapsule(
            c, NOTIFICATION_ID,
            "code_live_channel", "验证码实况",
            "短信 / 聊天里的验证码与取件码大字号展示，点按复制",
            "code_live_quiet",
            R.drawable.ic_live_code, accent,
        ).also { verifyCapsule = it }

        currentCode = hit.codes.joinToString("\n")
        currentCodes = hit.codes
        currentLabel = hit.label
        val sig = "${hit.codes.joinToString(",")}|${hit.label}|$source"
        if (sig == lastSig) return
        lastSig = sig

        val iconRes = R.drawable.ic_code_lock
        val validityText = "5 分钟内有效"
        val hintTail = if (hit.count > 1) "复制全部${hit.label}" else "复制验证码"
        val labelText = if (hit.count > 1) "${hit.label} ×${hit.count} · 来自 $source" else "${hit.label} · 来自 $source"

        cap.show(
            signature = sig,
            bigLayout = R.layout.live_code_card,
            title = "${hit.label} ${hit.code}",
            text = labelText,
            capsuleText = hit.code,
            capsuleIcon = ExtraIcons.render(c, iconRes, Color.WHITE, FlymeLive.dp(c, 18)),
            smallText = "${hit.label} ${hit.code}",
            click = CodeCopyReceiver.copyIntent(c),
            accentColor = accent,
            nightCapsuleBg = D_CAP_VERIFY,
        ) { rv, night ->
            val ink = if (night) D_INK else L_INK
            val topSub = if (night) D_TOP else L_SUB
            val bottomSub = if (night) D_BOTTOM else L_SUB
            val boldBottom = if (night) D_BOLD else L_INK
            val line = if (night) D_LINE else L_LINE
            val soft = if (night) D_SOFT_VERIFY else L_SOFT_VERIFY
            val copyIcon = if (night) D_COPY_VERIFY else ACCENT_VERIFY
            rv.setImageViewBitmap(
                R.id.code_badge,
                ExtraIcons.renderBoxed(c, iconRes, Color.WHITE, accent, FlymeLive.dp(c, 14), FlymeLive.dp(c, 4).toFloat(), 0.66f),
            )
            rv.setTextViewText(R.id.code_label, labelText)
            rv.setTextColor(R.id.code_label, topSub)
            rv.setTextViewText(R.id.code_validity, validityText)
            rv.setTextColor(R.id.code_validity, topSub)
            rv.setTextViewText(R.id.code_value, hit.code)
            rv.setTextColor(R.id.code_value, ink)
            rv.setImageViewBitmap(
                R.id.code_copy,
                ExtraIcons.renderBoxed(c, R.drawable.ic_code_copy, copyIcon, soft, FlymeLive.dp(c, 42), FlymeLive.dp(c, 12).toFloat(), 0.48f),
            )
            if (hit.count > 1) {
                val extraText = hit.codes.drop(1).joinToString("　　") { "· $it" }
                rv.setViewVisibility(R.id.code_extra_row, android.view.View.VISIBLE)
                rv.setTextViewText(R.id.code_extra_tag, extraText)
                rv.setTextColor(R.id.code_extra_tag, boldBottom)
            } else {
                rv.setViewVisibility(R.id.code_extra_row, android.view.View.GONE)
            }
            rv.setInt(R.id.code_divider, "setBackgroundColor", line)
            rv.setTextViewText(R.id.code_hint_tap, "点按任意位置")
            rv.setTextColor(R.id.code_hint_tap, boldBottom)
            rv.setTextViewText(R.id.code_hint, hintTail)
            rv.setTextColor(R.id.code_hint, bottomSub)
        }

        hideTask?.let { main.removeCallbacks(it) }
        val task = Runnable { if (currentCode == hit.code) cancelVerify(c) }
        hideTask = task
        main.postDelayed(task, VERIFY_TTL_MS)
        Diag.log("实况", "验证码：${hit.label} ${hit.codes.joinToString(",")} 来自 $source")
        Log.d(TAG, "识别到 ${hit.label} ${hit.codes.joinToString(",")} 来自 $source")
    }

    private fun cancelVerify(ctx: Context) {
        hideTask?.let { main.removeCallbacks(it) }
        hideTask = null
        verifyCapsule?.cancel()
        lastSig = null
        currentCode = ""
        currentLabel = ""
        currentCodes = emptyList()
    }

    // ==================== 取件码：常驻、批次聚合、点已取件才归档 ====================

    private fun onPickup(ctx: Context, hit: CodeParser.Hit, source: String, rawText: String) {
        val c = ctx.applicationContext
        val store = extractStore(rawText, source)
        PickupStore.prune(c)
        val changed = PickupStore.addOrUpdate(hit.codes, source, store, c)
        Diag.log("取件", "收到批次：${hit.codes.joinToString(",")} 来自 $source @ $store changed=$changed")
        renderPickup(c, force = false)
    }

    /** 从通知正文里提取驿站/柜机名，拿不到就用来源 App 名 */
    private fun extractStore(text: String, fallback: String): String {
        val markers = listOf("菜鸟驿站", "丰巢", "快递柜", "驿站", "快递超市", "取件点", "包裹柜")
        markers.firstOrNull { text.contains(it) }?.let { return it }
        val m = Regex("(?:在|至|到)([^，。；,\\s]{2,16}?(?:店|柜|点|驿站))").find(text)
        return m?.groupValues?.get(1) ?: fallback
    }

    /**
     * 渲染取件常驻卡。签名由「待取批次的 id + 码 + 驿站」决定，相同就跳过刷新。
     * @param force true 时忽略签名强制重绘（归档后/启动时）
     */
    fun renderPickup(ctx: Context, force: Boolean = true) {
        val c = ctx.applicationContext
        if (!ExtraSwitch.isEnabled(c, ExtraFeature.CODE)) {
            pickupCapsule?.cancel()
            pickupSig = null
            return
        }
        val pending = PickupStore.pending(c)
        if (pending.isEmpty()) {
            pickupCapsule?.cancel()
            pickupSig = null
            return
        }

        val sig = pending.joinToString("|") { "${it.id}:${it.codes.joinToString(",")}:${it.store}" }
        if (!force && sig == pickupSig) return
        pickupSig = sig

        val cap = pickupCapsule ?: ExtraLiveCapsule(
            c, PICKUP_NOTIFICATION_ID,
            "code_live_channel", "取件码实况",
            "取件码常驻展示，点「已取件」逐批归档",
            "code_live_quiet",
            R.drawable.ic_live_code, ACCENT_PICKUP,
        ).also { pickupCapsule = it }

        val latest = pending[0]
        val mainCode = latest.codes.firstOrNull().orEmpty()
        val sameBatch = latest.codes.drop(1)
        val totalCodes = pending.sumOf { it.codes.size }
        val batchCount = pending.size
        val labelText = if (batchCount > 1) "取件码 · $batchCount 批 / $totalCodes 件" else "取件码 · ${latest.store}"
        val title = "取件码 $mainCode"
        val capsuleText = if (batchCount > 1) "取件码 ×$batchCount" else mainCode

        cap.show(
            signature = sig,
            bigLayout = R.layout.live_pickup_card,
            title = title,
            text = labelText,
            capsuleText = capsuleText,
            capsuleIcon = ExtraIcons.render(c, R.drawable.ic_code_box, Color.WHITE, FlymeLive.dp(c, 18)),
            smallText = if (batchCount > 1) "取件码 $mainCode 等 $batchCount 批" else "取件码 $mainCode",
            click = CodeCopyReceiver.openRecordsIntent(c),
            accentColor = ACCENT_PICKUP,
            nightCapsuleBg = D_CAP_PICKUP,
        ) { rv, night ->
            val ink = if (night) D_INK else L_INK
            val topSub = if (night) D_TOP else L_SUB
            val bottomSub = if (night) D_BOTTOM else L_SUB
            val boldInk = if (night) D_BOLD else ink

            rv.setImageViewBitmap(
                R.id.pk_badge,
                ExtraIcons.renderBoxed(c, R.drawable.ic_code_box, Color.WHITE, ACCENT_PICKUP, FlymeLive.dp(c, 14), FlymeLive.dp(c, 4).toFloat(), 0.66f),
            )
            rv.setTextViewText(R.id.pk_label, labelText)
            rv.setTextColor(R.id.pk_label, topSub)
            rv.setTextColor(R.id.pk_persist, topSub)

            rv.setTextViewText(R.id.pk_value, mainCode)
            rv.setTextColor(R.id.pk_value, ink)
            if (sameBatch.isNotEmpty()) {
                rv.setViewVisibility(R.id.pk_same_batch, android.view.View.VISIBLE)
                rv.setTextViewText(R.id.pk_same_batch, sameBatch.joinToString("　") { "· $it" })
                rv.setTextColor(R.id.pk_same_batch, boldInk)
            } else {
                rv.setViewVisibility(R.id.pk_same_batch, android.view.View.GONE)
            }

            // 已取件按钮：主批次
            rv.setOnClickPendingIntent(R.id.pk_pick_btn, CodeCopyReceiver.pickedIntent(c, latest.id, 100))
            rv.setTextColor(R.id.pk_pick_text, Color.WHITE)

            // 其余批次行（最多 2 行）
            val rowIds = intArrayOf(R.id.pk_other_row_1, R.id.pk_other_row_2)
            val textIds = intArrayOf(R.id.pk_other_text_1, R.id.pk_other_text_2)
            val pickIds = intArrayOf(R.id.pk_other_pick_1, R.id.pk_other_pick_2)
            for (i in 0..1) {
                if (i < pending.size - 1) {
                    val b = pending[i + 1]
                    rv.setViewVisibility(rowIds[i], android.view.View.VISIBLE)
                    rv.setTextViewText(textIds[i], "${b.store} · ${b.displayCodes}")
                    rv.setTextColor(textIds[i], ink)
                    rv.setTextColor(pickIds[i], ACCENT_PICKUP)
                    rv.setOnClickPendingIntent(pickIds[i], CodeCopyReceiver.pickedIntent(c, b.id, 101 + i))
                } else {
                    rv.setViewVisibility(rowIds[i], android.view.View.GONE)
                }
            }

            rv.setInt(R.id.pk_divider, "setBackgroundColor", if (night) D_LINE else L_LINE)
            rv.setTextViewText(R.id.pk_hint, "点按查看取件记录")
            rv.setTextColor(R.id.pk_hint, bottomSub)
            if (batchCount > 3) {
                rv.setViewVisibility(R.id.pk_more, android.view.View.VISIBLE)
                rv.setTextViewText(R.id.pk_more, "另有 ${batchCount - 3} 批 ›")
            } else {
                rv.setViewVisibility(R.id.pk_more, android.view.View.GONE)
            }
        }
    }

    /** 归档某批（接收器调用） */
    fun markPicked(ctx: Context, batchId: String) {
        if (batchId.isEmpty()) return
        PickupStore.markPicked(batchId, ctx.applicationContext)
        afterPickupChange(ctx)
    }

    /** 全部归档（接收器/记录页调用） */
    fun markAllPicked(ctx: Context) {
        PickupStore.markAllPicked(ctx.applicationContext)
        afterPickupChange(ctx)
    }

    private fun afterPickupChange(ctx: Context) {
        renderPickup(ctx, force = true)
        runCatching { ctx.sendBroadcast(Intent(MainActivity.ACTION_REFRESH_PICKUPS)) }
    }

    /** 打开 App 并跳到行程页取件记录区 */
    fun openRecords(ctx: Context) {
        val i = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_PICKUPS, true)
        }
        ctx.startActivity(i)
    }

    // ==================== 复制 / 开关 / 恢复 ====================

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
        val c = context.applicationContext
        cancelVerify(c)
        pickupCapsule?.cancel()
        pickupSig = null
        PickupStore.clearPending(c)
        runCatching { c.sendBroadcast(Intent(MainActivity.ACTION_REFRESH_PICKUPS)) }
    }

    /** App 启动时把常驻取件卡补回来（进程重启后通知需要重建） */
    fun restoreOnLaunch(context: Context) {
        val c = context.applicationContext
        if (ExtraSwitch.isEnabled(c, ExtraFeature.CODE) && PickupStore.pending(c).isNotEmpty()) {
            renderPickup(c, force = true)
        }
    }
}
