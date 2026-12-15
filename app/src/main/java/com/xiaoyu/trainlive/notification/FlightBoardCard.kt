package com.xiaoyu.trainlive.notification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.xiaoyu.trainlive.R

/**
 * 航班「展开实况卡」—— 方案 G（航线时间轴），配色沿用方案 C 家族的白底蓝调。
 *
 * 结构与 TrainLive 火车卡同一家族：透明底、由 Flyme 圆角容器当卡面（铺满、无二次圆角），
 * 智行蓝 #2E7BF6 为主色，蓝渐变图标块、浅蓝信息砖、白底深蓝字。
 * ```
 * ┌──────────────────────────────────────────────────┐
 * │ [✈] MU5101  上海虹桥 → 北京首都         ( 正在登机 )│
 * │ 出发 · 上海虹桥        2 小时 35 分      到达 · 北京首都│
 * │ 08:30        - - - - ✈ - - - -          11:05     │
 * │ ┌────────┐ ┌────────┐ ┌────────┐ ┌────────┐       │
 * │ │登机口   │ │登机时间 │ │值机柜台 │ │座位     │       │
 * │ │C18     │ │07:50   │ │F01     │ │32A     │       │
 * │ └────────┘ └────────┘ └────────┘ └────────┘       │
 * └──────────────────────────────────────────────────┘
 * ```
 *  - 顶部：图标块 + 航班号 + 航线副标题 + 状态软胶囊；
 *  - 中部：左右对称大时刻，中间虚线航线 + 飞行时长，飞机圆点按真实进度落位；
 *  - 底部：四块信息砖——登机口（白底 + 品牌蓝字，唯一高亮）/ 登机时间 / 值机柜台 / 座位；
 *  - 右下角一团极淡的蓝色径向光晕，给纯白卡面一点纵深（夜间减弱）。
 *
 * 日间：文字深墨 #14181E / 次要 #6E7B8B，信息砖 #EDF4FF + 深蓝字 #1558C9；
 * 夜间：文字转白、主色提亮 #6FB0FF，信息砖改半透明白玻璃。整卡画成位图，
 * 避免 Flyme 渲染展开卡时覆盖 TextView 颜色。
 */
object FlightBoardCard {

    /**
     * 实况卡内容区左右让出的宽度（dp）：Flyme 圆角容器外边距 + 内边距（魅族 22 / Flyme 12.7 实测）。
     * 位图宽度按屏宽减去两侧留白取，ImageView 用 match_parent 铺满，避免横向拉伸。
     */
    private const val SIDE_INSET_DP = 32.0f

    /** 展开卡内容高度（dp）。实测限高约 118~120dp，取 116dp：三行之间多留一点呼吸感，仍不被裁。 */
    const val CARD_H_DP = 116f

    internal fun render(context: Context, card: LiveCard, night: Boolean): Bitmap {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val w = (dm.widthPixels - SIDE_INSET_DP * 2 * d).toInt().coerceAtLeast((260 * d).toInt())
        val h = (CARD_H_DP * d).toInt()

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setDensity(dm.densityDpi)
        val c = Canvas(bmp)

        val sansBold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val sans = Typeface.DEFAULT

        // —— 明暗两套色板（C 的底 + D 的蓝）——
        val ink = if (night) Color.WHITE else 0xFF14181E.toInt()
        val sub = if (night) 0xFFC4CAD3.toInt() else 0xFF6B7078.toInt()
        val meta = if (night) 0xFFB3C0D1.toInt() else 0xFF6E7B8B.toInt()
        val faint = if (night) 0xFF8E9BAC.toInt() else 0xFF9AA7B7.toInt()
        val accent = if (night) 0xFF7CC0FF.toInt() else 0xFF2E7BF6.toInt()
        val accentDeep = if (night) 0xFFA8D3FF.toInt() else 0xFF1558C9.toInt()
        // 四块信息砖统一用「比卡面稍亮一点」的半透明白：Flyme 卡面是半透明灰蓝，
        // 纯白/实色浅蓝会像贴上去的补丁，半透明才能融进背景；高亮只靠数值颜色区分。
        // 夜间卡面是深墨色，半透明底要再亮一档（约 16% 白）才看得出「砖」的形状
        val chipBg = if (night) 0x2BFFFFFF else 0x4DFFFFFF
        val chipBorder = if (night) 0x3DFFFFFF else 0x59FFFFFF

        val x0 = 12.5f * d
        val x1 = w - 12.5f * d
        val innerW = x1 - x0
        val top = 7f * d

        // 右下角极淡的蓝色光晕（先画，垫在所有内容下面）
        run {
            val glowR = innerW * 0.46f
            val gcx = x1 - innerW * 0.04f
            val gcy = h + innerW * 0.02f
            val gAlpha = if (night) 0x2E else 0x1F
            val gp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    gcx, gcy, glowR,
                    intArrayOf(
                        ColorUtils.setAlphaComponent(accent, gAlpha),
                        ColorUtils.setAlphaComponent(accent, 0),
                    ),
                    floatArrayOf(0f, 0.72f),
                    Shader.TileMode.CLAMP,
                )
            }
            c.drawCircle(gcx, gcy, glowR, gp)
        }

        // ── 第一行：蓝色渐变图标块 + 航班号 + 航线副标题 + 状态胶囊 ──
        val tile = 16f * d
        val tileR = 5f * d
        val tileRect = RectF(x0, top, x0 + tile, top + tile)
        c.drawRoundRect(
            tileRect, tileR, tileR,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    tileRect.left, tileRect.top, tileRect.right, tileRect.bottom,
                    0xFF4A94FF.toInt(), 0xFF2E7BF6.toInt(), Shader.TileMode.CLAMP,
                )
            },
        )
        val iconInset = 3.9f * d
        drawTintedIcon(
            c, context, R.drawable.ic_flight_card,
            RectF(x0 + iconInset, top + iconInset, x0 + tile - iconInset, top + tile - iconInset),
            Color.WHITE,
        )

        // 状态软胶囊：实心状态色 + 自动黑/白字，和火车卡 / 状态栏胶囊同一套规则
        val stText = card.statusShort.ifBlank { card.statusLabel }.ifBlank { "航班动态" }
        val pillBg = runCatching { Color.parseColor(card.statusColor) }
            .getOrDefault(0xFF2E7BF6.toInt())
        val onPill = if (ColorUtils.calculateLuminance(pillBg) > 0.36) 0xFF16181C.toInt() else Color.WHITE
        val pillH = 15.5f * d
        val pillPadH = 7f * d
        val pillPaint = tp(sansBold, 9.2f * d, 0.02f)
        val pillTextMax = innerW * 0.38f - pillPadH * 2
        if (pillPaint.measureText(stText) > pillTextMax) {
            pillPaint.textSize = (pillPaint.textSize * pillTextMax / pillPaint.measureText(stText))
                .coerceAtLeast(7.6f * d)
        }
        val pillW = pillPaint.measureText(stText) + pillPadH * 2
        val pillX = x1 - pillW
        val pillY = top + (tile - pillH) / 2f
        val pillRect = RectF(pillX, pillY, x1, pillY + pillH)
        val pillPath = Path().apply {
            addRoundRect(pillRect, pillH / 2f, pillH / 2f, Path.Direction.CW)
        }
        c.save()
        c.clipPath(pillPath)
        c.drawRect(
            pillRect,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    pillX, pillY, pillX, pillY + pillH,
                    ColorUtils.blendARGB(pillBg, Color.WHITE, 0.16f), pillBg, Shader.TileMode.CLAMP,
                )
            },
        )
        c.drawRect(
            pillX, pillY, x1, pillY + 0.8f * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorUtils.setAlphaComponent(Color.WHITE, 70) },
        )
        c.restore()
        pillPaint.color = onPill
        c.drawText(
            stText, pillX + pillPadH,
            centerBaseline(pillPaint, pillY + pillH / 2f),
            pillPaint,
        )

        // 航班号
        val row1Cy = top + tile / 2f
        val noPaint = tp(sansBold, 14.5f * d, 0.01f)
        val noText = card.trainNo.ifBlank { "航班" }
        val noX = x0 + tile + 5f * d
        val noW = drawFit(
            c, noText, noX, centerBaseline(noPaint, row1Cy),
            (pillX - 4f * d - noX).coerceAtLeast(20f * d), noPaint, 10.5f * d, ink, ellipsize = true,
        )

        // 航线副标题（小号 meta 字）
        val from = card.fromStation.ifBlank { "" }
        val to = card.toStation.ifBlank { "" }
        val routeSub = when {
            from.isNotBlank() && to.isNotBlank() -> "$from → $to"
            from.isNotBlank() -> from
            to.isNotBlank() -> to
            else -> card.route
        }
        if (routeSub.isNotBlank()) {
            val subX = noX + noW + 5f * d
            val subMax = pillX - 5f * d - subX
            if (subMax > 16f * d) {
                val subPaint = tp(sans, 9.2f * d, 0.01f)
                drawFit(
                    c, routeSub, subX, centerBaseline(subPaint, row1Cy + 0.3f * d),
                    subMax, subPaint, 7.6f * d, meta, ellipsize = true,
                )
            }
        }

        // ── 第二行：左右大时刻 + 中心虚线航线（飞机按进度落位）──
        val row2Top = top + tile + 7f * d
        val colW = innerW * 0.285f
        // 未知时刻统一用 "--:--"：大号「—」会被看成一条横杠
        val depUnknown = card.timeText.isBlank()
        val arrUnknown = card.arriveTimeText.isBlank() || card.arriveTimeText == "—"
        val depT = if (depUnknown) "--:--" else card.timeText
        val arrT = if (arrUnknown) "--:--" else card.arriveTimeText

        // 出发：小标签 + 大时刻
        val colLabelPaint = tp(sansBold, 8.8f * d, 0.02f)
        val fromLabel = if (from.isNotBlank()) "出发 · $from" else "出发"
        val toLabel = if (to.isNotBlank()) "到达 · $to" else "到达"
        drawFit(
            c, fromLabel, x0, row2Top + 8.6f * d,
            colW, colLabelPaint, 7.2f * d, meta, ellipsize = true,
        )
        val timePaint = tp(sansBold, 21.5f * d, 0.005f)
        drawFit(
            c, depT, x0, row2Top + 29.5f * d,
            colW, timePaint, 14f * d, if (depUnknown) meta else ink, ellipsize = true,
        )

        // 到达：右对齐
        val toLabelW = fitWidth(toLabel, colLabelPaint, colW, 7.2f * d)
        drawFit(
            c, toLabel, x1 - toLabelW, row2Top + 8.6f * d,
            colW, colLabelPaint, 7.2f * d, meta, ellipsize = false,
        )
        val arrColor = if (arrUnknown) meta else ink
        val arrW = fitWidth(arrT, timePaint, colW, 14f * d)
        timePaint.color = arrColor
        c.drawText(arrT, x1 - arrW, row2Top + 29.5f * d, timePaint)

        // 中心：飞行时长 + 虚线 + 飞机圆点
        val lineL = x0 + colW + 3f * d
        val lineR = x1 - colW - 3f * d
        val lineY = row2Top + 20.5f * d
        if (lineR - lineL > 14f * d) {
            // 时长（如「2 小时 35 分」），没有可用到达时刻就不画
            val dur = durationText(card.timeText, card.arriveTimeText)
            if (dur.isNotBlank()) {
                val durPaint = tp(sansBold, 8.4f * d, 0.02f).apply {
                    color = meta
                    textAlign = Paint.Align.CENTER
                }
                c.drawText(dur, (lineL + lineR) / 2f, row2Top + 9.4f * d, durPaint)
            }

            // 虚线航线
            val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.6f * d
                strokeCap = Paint.Cap.ROUND
                // 线上卡片底色是半透明灰蓝，设计稿的 #BFD6F5 会糊掉，压深一档保证可见
                color = if (night) 0x80FFFFFF.toInt() else 0xFFA8C8F3.toInt()
                pathEffect = DashPathEffect(floatArrayOf(3.2f * d, 2.8f * d), 0f)
            }
            c.drawLine(lineL, lineY, lineR, lineY, dashPaint)

            // 飞机圆点：按真实行程进度在航线上落位（两端留出半径，别压到时刻上）
            val dotR = 6.4f * d
            val p = card.progress.coerceIn(0, 100) / 100f
            val dotCx = (lineL + (lineR - lineL) * p).coerceIn(lineL + dotR * 0.6f, lineR - dotR * 0.6f)
            c.drawCircle(
                dotCx, lineY + 0.9f * d, dotR + 0.9f * d,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = ColorUtils.setAlphaComponent(accent, if (night) 50 else 40)
                },
            )
            c.drawCircle(dotCx, lineY, dotR, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent })
            val dotIcon = if (card.progress >= 100) R.drawable.ic_check_card else R.drawable.ic_flight_card
            val ic = 4.0f * d
            drawTintedIcon(
                c, context, dotIcon,
                RectF(dotCx - ic, lineY - ic, dotCx + ic, lineY + ic),
                Color.WHITE,
            )
        }

        // ── 第三行：四块信息砖（登机口高亮 / 登机时间 / 值机柜台 / 座位）──
        val chipH = 37f * d
        val chipBottom = h - 6f * d
        val chipTop = chipBottom - chipH
        val chipGap = 4.2f * d
        val chipW = (innerW - chipGap * 3) / 4f
        // 四块信息砖按节点换内容：
        //  - 出发前 / 登机中：登机口（高亮）/ 登机时间 / 值机柜台 / 座位
        //  - 飞行中：        目的地（高亮）/ 飞行时长 / 座位 / 登机口
        //  - 落地后：        行李转盘（高亮）/ 到达时间 / 座位 / 登机口
        val statusWord = card.statusShort.ifBlank { card.statusLabel }
        val durText = durationText(card.timeText, card.arriveTimeText)
            .replace(" 小时 ", "h").replace(" 小时", "h")
            .replace(" 分钟", "m").replace(" 分", "m")
        val landed = card.progress >= 100 || statusWord.contains("落地") ||
            statusWord.contains("到达") || statusWord.contains("行李")
        val inFlight = !landed && (card.progress > 0 || statusWord.contains("起飞") ||
            statusWord.contains("飞行") || statusWord.contains("降落") || statusWord.contains("途中"))
        val baggageText = card.baggage.ifBlank { "" }.let { raw ->
            if (raw.isNotEmpty() && raw.all { it.isDigit() }) "$raw 号" else raw
        }
        val chips: Array<Triple<String, String, Boolean>> = when {
            landed -> arrayOf(
                Triple("行李转盘", baggageText, true),
                Triple("到达时间", if (arrUnknown) "" else card.arriveTimeText, false),
                Triple("座位", card.seat, false),
                Triple("登机口", card.gate, false),
            )
            inFlight -> arrayOf(
                Triple("目的地", card.toStation, true),
                Triple("飞行时长", durText, false),
                Triple("座位", card.seat, false),
                Triple("登机口", card.gate, false),
            )
            else -> arrayOf(
                Triple("登机口", card.gate, true),
                Triple("登机时间", card.boardingTime, false),
                Triple("值机柜台", card.counter, false),
                Triple("座位", card.seat, false),
            )
        }
        for (i in chips.indices) {
            val cx = x0 + i * (chipW + chipGap)
            val r = RectF(cx, chipTop, cx + chipW, chipTop + chipH)
            val cr = 7.4f * d
            val isGate = chips[i].third
            c.drawRoundRect(
                r, cr, cr,
                Paint(Paint.ANTI_ALIAS_FLAG).apply { color = chipBg },
            )
            c.drawRoundRect(
                RectF(r.left + 0.5f * d, r.top + 0.5f * d, r.right - 0.5f * d, r.bottom - 0.5f * d),
                cr, cr,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1f * d
                    color = chipBorder
                },
            )
            val pad = 8f * d
            val lp = tp(sans, 8.8f * d, 0.01f).apply { color = meta }
            c.drawText(chips[i].first, cx + pad, chipTop + 10.8f * d, lp)
            if (isGate && chips[i].first == "登机口") {
                val gw = lp.measureText(chips[i].first)
                val gp = tp(sans, 5.8f * d, 0.06f).apply { color = faint }
                c.drawText("GATE", cx + pad + gw + 2f * d, chipTop + 10.5f * d, gp)
            }

            val raw = chips[i].second
            val v = raw.ifBlank { "—" }
            val vp = tp(sansBold, 15.5f * d, 0f)
            val valueColor = when {
                raw.isBlank() -> meta
                isGate -> accent
                else -> accentDeep
            }
            drawFit(
                c, v, cx + pad, chipTop + 29.6f * d,
                chipW - pad * 2, vp, 9.8f * d,
                valueColor, ellipsize = true,
            )
        }
        return bmp
    }

    /** 计算飞行时长（如「2 小时 35 分」）；时刻缺失 / 非法 / 同刻返回空 */
    private fun durationText(dep: String, arr: String): String {
        val a = parseHm(dep) ?: return ""
        val b = parseHm(arr) ?: return ""
        val diff = (b - a + 24 * 60) % (24 * 60)
        if (diff <= 0) return ""
        val hh = diff / 60
        val mm = diff % 60
        return when {
            hh > 0 && mm > 0 -> "$hh 小时 $mm 分"
            hh > 0 -> "$hh 小时"
            else -> "$mm 分钟"
        }
    }

    private fun parseHm(s: String): Int? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(s.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }

    /** 计算 [paint] 在 [maxW] 内画下 [text] 后的宽度（会临时缩字号，算完还原） */
    private fun fitWidth(text: String, paint: TextPaint, maxW: Float, minSizePx: Float): Float {
        val base = paint.textSize
        val w0 = paint.measureText(text)
        if (w0 > maxW) {
            paint.textSize = (base * maxW / w0).coerceAtLeast(minSizePx)
        }
        val out = paint.measureText(text).coerceAtMost(maxW)
        paint.textSize = base
        return out
    }

    private fun tp(tf: Typeface, sizePx: Float, letterSpacing: Float): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = tf
            textSize = sizePx
            this.letterSpacing = letterSpacing
        }

    private fun centerBaseline(paint: Paint, centerY: Float): Float {
        val fm = paint.fontMetrics
        return centerY - (fm.ascent + fm.descent) / 2f
    }

    /**
     * 画一段「必须放进 maxW」的文字：先等比缩字号，缩到 minSize 还放不下再截断加省略号。
     * 返回实际绘制宽度。
     */
    private fun drawFit(
        c: Canvas,
        text: String,
        x: Float,
        baseline: Float,
        maxW: Float,
        paint: TextPaint,
        minSizePx: Float,
        color: Int,
        ellipsize: Boolean,
    ): Float {
        if (text.isEmpty() || maxW <= 0f) return 0f
        paint.color = color
        val base = paint.textSize
        val w0 = paint.measureText(text)
        if (w0 > maxW) {
            paint.textSize = (base * maxW / w0).coerceAtLeast(minSizePx)
        }
        var out = text
        if (paint.measureText(out) > maxW) {
            val ell = "…"
            if (ellipsize) {
                val ellW = paint.measureText(ell)
                var cut = out.length
                while (cut > 0 && paint.measureText(out.substring(0, cut)) + ellW > maxW) cut--
                out = if (cut > 0) out.substring(0, cut) + ell else ell
            } else {
                var cut = out.length
                while (cut > 0 && paint.measureText(out.substring(0, cut)) > maxW) cut--
                out = out.substring(0, cut)
            }
        }
        c.drawText(out, x, baseline, paint)
        return paint.measureText(out)
    }

    private fun drawTintedIcon(c: Canvas, context: Context, res: Int, box: RectF, tint: Int) {
        val drawable = ContextCompat.getDrawable(context, res) ?: return
        drawable.setTint(tint)
        drawable.setBounds(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt())
        drawable.draw(c)
    }
}
