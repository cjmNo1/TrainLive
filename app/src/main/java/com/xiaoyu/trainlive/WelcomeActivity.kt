package com.xiaoyu.trainlive

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.xiaoyu.trainlive.nav.NavArrow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 首次启动的功能引导（5 页，按当前真实功能排布）：
   ① 行程实况卡　② 高德导航实况　③ 取件码常驻　④ 桌面插件库（四款）　⑤ 权限开启
 *
 * 视觉与 App 整体一致：智行蓝渐变 + 白色圆角卡 + 悬浮胶囊按钮；
 * 动画全部用原生 View 动画/属性动画做，不引入任何新依赖：
 *  - 背景两枚光斑缓慢漂浮
 *  - 页面滑到眼前时，标题、说明、卡片依次上浮
 *  - 卡片示意各有动效：轨道进度生长、导航箭头弹入、绿橙码卡交替弹入、四款插件缩略图弹入、权限行依次弹入
 *  - 底部页码点随滑动平滑缩放
 *
 * 看过一次就写 SharedPreferences，之后启动直接进主界面；
 * 关于页的「重新查看功能引导」带 force=1，可以反复看。
 */
class WelcomeActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("trainlive_welcome", Context.MODE_PRIVATE) }
    private lateinit var scroller: WelcomeScrollView
    private lateinit var row: LinearLayout
    private lateinit var dots: List<View>

    private var pageWidth = 0
    private var current = 0
    private val played = BooleanArray(PAGE_COUNT)

    private fun goToPage(index: Int) {
        scroller.smoothScrollTo(index * pageWidth, 0)
    }

    companion object {
        private const val PAGE_COUNT = 5
        private const val SEEN_KEY = "seen_v2_4"
        private const val DOT_ON = 0xFF2E7BF6.toInt()
        private const val DOT_OFF = 0xFFC9CED8.toInt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val force = intent.getBooleanExtra("force", false)
        if (!force && prefs.getBoolean(SEEN_KEY, false)) {
            enterMain(direct = true)
            return
        }

        setContentView(R.layout.activity_welcome)
        scroller = findViewById(R.id.welcome_scroller)
        row = findViewById(R.id.welcome_pages_row)
        buildDots()

        findViewById<View>(R.id.welcome_skip).setOnClickListener { finishWelcome() }
        findViewById<View>(R.id.welcome_next).setOnClickListener {
            if (current == PAGE_COUNT - 1) finishWelcome()
            else goToPage(current + 1)
        }

        scroller.setOnScrollChangeListener { _, x, _, _, _ -> onScroll(x) }

        row.post {
            pageWidth = scroller.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            // 页宽必须显式给：row 是 wrap_content，子页写 match_parent 会退化成内容宽度，
            // 下一页就会从屏幕右边露出来。
            for (i in 0 until PAGE_COUNT) {
                val page = row.getChildAt(i) ?: continue
                val lp = page.layoutParams
                lp.width = pageWidth
                page.layoutParams = lp
            }
            // 手势翻页由自定义容器负责：禁掉惯性、一次手势只走相邻页
            scroller.pageWidth = pageWidth
            scroller.pageCount = PAGE_COUNT
            scroller.scrollTo(0, 0)
            playPage(0)
            animateOrbs()
        }
    }

    /** 返回键等同「跳过」：别让用户卡在引导页，也别下次一开又看一遍 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWelcome()
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    // —— 页码点 ——
    private fun buildDots() {
        val box = findViewById<LinearLayout>(R.id.welcome_dots)
        val size = dp(7f)
        dots = (0 until PAGE_COUNT).map { i ->
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    if (i > 0) marginStart = dp(9f)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (i == 0) DOT_ON else DOT_OFF)
                }
                val s = if (i == 0) 1.5f else 1f
                scaleX = s
                scaleY = s
            }.also { box.addView(it) }
        }
    }

    private fun updateDots() {
        dots.forEachIndexed { i, dot ->
            (dot.background as? GradientDrawable)?.setColor(if (i == current) DOT_ON else DOT_OFF)
            val s = if (i == current) 1.5f else 1f
            dot.animate().scaleX(s).scaleY(s).setDuration(180).start()
        }
        findViewById<TextView>(R.id.welcome_next).text =
            if (current == PAGE_COUNT - 1) "开始使用" else "下一步"
    }

    // —— 滑动：播放入场动画 + 轻微视差 ——
    private fun onScroll(x: Int) {
        if (pageWidth <= 0) return
        val pos = x.toFloat() / pageWidth.toFloat()

        for (i in 0 until PAGE_COUNT) {
            val page = row.getChildAt(i) as? ViewGroup ?: continue
            val d = pos - i
            if (abs(d) < 0.55f && !played[i]) playPage(i)
            // 只挪卡片，不动整页，避免和滚动打架
            val card = page.getChildAt(page.childCount - 1)
            if (card != null) card.translationX = (-d * 24f).coerceIn(-24f, 24f)
        }

        val nearest = pos.roundToInt().coerceIn(0, PAGE_COUNT - 1)
        if (nearest != current) {
            current = nearest
            updateDots()
        }
    }

    private fun animViews(page: ViewGroup): List<View> {
        val out = mutableListOf<View>()
        fun walk(v: View) {
            if (v.tag as? String == "anim") out.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(page)
        return out
    }

    private fun playPage(index: Int) {
        if (played[index]) return
        played[index] = true
        val page = row.getChildAt(index) as? ViewGroup ?: return

        animViews(page).forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = 22f
            v.scaleX = 0.98f
            v.scaleY = 0.98f
            v.animate()
                .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setStartDelay((70 * i).toLong())
                .setDuration(440)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }

        when (index) {
            0 -> animateTrack()
            1 -> animateArrow()
            2 -> animateCodes()
            3 -> animateWidgets()
            4 -> animatePermissions()
        }
    }

    /** 第 1 页：进度条生长 + 小火车沿轨走 + 轻微上下浮动 */
    private fun animateTrack() {
        val fill = findViewById<View>(R.id.welcome_track_fill)
        val dot = findViewById<View>(R.id.welcome_train_dot)
        fill.post {
            val target = ((fill.parent as View).width - dp(4f)).coerceAtLeast(1)
            ValueAnimator.ofInt(0, target).apply {
                startDelay = 320
                duration = 950
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener {
                    val w = it.animatedValue as Int
                    val lp = fill.layoutParams
                    lp.width = w
                    fill.layoutParams = lp
                    dot.translationX = (w - dot.width).coerceAtLeast(0).toFloat()
                }
            }.start()
        }
        ObjectAnimator.ofFloat(dot, "translationY", 0f, -3f, 0f).apply {
            duration = 1500
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
        }.start()
    }

    /** 第 2 页：复用导航卡那枚蓝色圆角箭头，弹入 */
    private fun animateArrow() {
        val arrow = findViewById<ImageView>(R.id.welcome_arrow)
        val size = dp(66f)
        arrow.setImageBitmap(
            NavArrow.drawBoxed(
                maneuverId = 3,
                arrowColor = Color.WHITE,
                bgColor = 0xFF2E7BF6.toInt(),
                size = size,
                radius = dp(18f).toFloat(),
                arrowScale = 0.60f,
            )
        )
        arrow.alpha = 0f
        arrow.scaleX = 0.4f
        arrow.scaleY = 0.4f
        arrow.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setStartDelay(300)
            .setDuration(620)
            .setInterpolator(OvershootInterpolator(1.4f))
            .start()
    }

    /** 第 4 页：四款插件缩略图依次弹入 */
    private fun animateWidgets() {
        val items = listOf(
            findViewById<View>(R.id.welcome_widget_0),
            findViewById<View>(R.id.welcome_widget_1),
            findViewById<View>(R.id.welcome_widget_2),
            findViewById<View>(R.id.welcome_widget_3),
        )
        items.forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = 40f
            v.animate()
                .alpha(1f).translationY(0f)
                .setStartDelay((300 + 140 * i).toLong())
                .setDuration(520)
                .setInterpolator(OvershootInterpolator(0.9f))
                .start()
        }
    }

    /** 第 3 页：绿色验证码卡、橙色取件码卡交替弹入 */
    private fun animateCodes() {
        val cards = listOf(
            findViewById<View>(R.id.welcome_code_green),
            findViewById<View>(R.id.welcome_code_orange),
        )
        cards.forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = 46f
            v.animate()
                .alpha(1f).translationY(0f)
                .setStartDelay((330 + 190 * i).toLong())
                .setDuration(520)
                .setInterpolator(OvershootInterpolator(0.9f))
                .start()
        }
    }

    /** 第 4 页：三项权限依次弹出 */
    private fun animatePermissions() {
        val rows = listOf(
            findViewById<View>(R.id.welcome_perm_calendar),
            findViewById<View>(R.id.welcome_perm_notify),
            findViewById<View>(R.id.welcome_perm_a11y),
        )
        rows.forEachIndexed { i, v ->
            v.alpha = 0f
            v.scaleX = 0.86f
            v.scaleY = 0.86f
            v.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setStartDelay((300 + 150 * i).toLong())
                .setDuration(480)
                .setInterpolator(OvershootInterpolator(0.8f))
                .start()
        }
    }

    /** 背景两枚光斑缓慢往返，制造渐变在流动的感觉 */
    private fun animateOrbs() {
        val a = findViewById<View>(R.id.welcome_orb1) ?: return
        val b = findViewById<View>(R.id.welcome_orb2) ?: return
        listOf(
            Triple(a, "translationX", floatArrayOf(0f, 70f, 0f)),
            Triple(a, "translationY", floatArrayOf(0f, 44f, 0f)),
            Triple(b, "translationX", floatArrayOf(0f, -64f, 0f)),
            Triple(b, "translationY", floatArrayOf(0f, -50f, 0f)),
        ).forEachIndexed { i, (view, prop, values) ->
            ObjectAnimator.ofFloat(view, prop, *values).apply {
                duration = (9000 + i * 700).toLong()
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
            }.start()
        }
    }

    private fun finishWelcome() {
        prefs.edit().putBoolean(SEEN_KEY, true).apply()
        // 从关于页主动重看时复用栈里的主界面；直接从桌面 force 启动时也能进得去
        if (intent.getBooleanExtra("force", false)) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            finish()
            return
        }
        // 首次看完引导：先走权限向导，逐项检查后再进主界面
        startActivity(Intent(this, PermissionGuideActivity::class.java))
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    private fun enterMain(direct: Boolean, openStatus: Boolean = false) {
        val intent = Intent(this, MainActivity::class.java)
        if (openStatus) intent.putExtra("open_status", true)
        startActivity(intent)
        overridePendingTransition(
            if (direct) 0 else android.R.anim.fade_in,
            if (direct) 0 else android.R.anim.fade_out,
        )
        finish()
    }
}
