package com.xiaoyu.trainlive.widget

import android.content.Context
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

/**
 * 「每日一句」文案池与风格切换（合规说明见 THIRD_PARTY_NOTICES.md）。
 *
 * 合规要点：
 * - 五款风格（摆烂人生 / 励志人生 / 每日一句英语 / 极简日常 / 赛博霓虹）的全部文案
 *   均为本项目撰写/整理的通用短句，不引用、不改写任何已发表作品
 *   （歌曲歌词、电影台词、名人名言等）的独创性表达；
 * - 英文款为本项目编写的简单句 + 对应中文释义，非名人名言摘抄；
 * - 文案池仅用于桌面卡片「每日一换」展示，不从任何平台抓取内容；
 * - 点按卡片只在本地五款风格间循环，不跳转任何第三方 App、不建立内容关联。
 *
 * 「每日一换」算法：index = epochDay mod 当前风格池长度。
 * 同一天任何时刻都是同一句（确定性），跨天自动切换；不用随机数，避免刷新乱跳。
 */
object DailyQuotes {

    data class Line(val main: String, val sub: String = "")
    data class Quote(val main: String, val sub: String, val kicker: String, val meta: String)

    private data class Style(val name: String, val kicker: String, val lines: List<Line>)

    private val STYLES = listOf(
        Style(
            name = "摆烂人生",
            kicker = "摆烂人生 · 今日签",
            lines = listOf(
                Line("今天的计划，是先把明天的自己原谅。"),
                Line("万事俱备，只差一点想动的力气。"),
                Line("躺平不是放弃，是给心情留个缓坡。"),
                Line("努力要有回响，沙发也要有真相。"),
                Line("先歇一会儿，世界不会因为我暂停就塌。"),
                Line("进度条卡住，那就先喝口水。"),
                Line("聪明的休息，是不跟自己较劲。"),
                Line("没有进度的一天，也算认真生活。"),
                Line("别催我，我在给懒散找个合理名字。"),
                Line("今天的目标：把「改天」改成「今天算了」。"),
                Line("风很大，我决定先不跟它讲道理。"),
                Line("电量低时，先打开省电模式。"),
            ),
        ),
        Style(
            name = "励志人生",
            kicker = "RISE & SHINE",
            lines = listOf(
                Line("把今天跑完，明天才有资格谈远方。"),
                Line("你埋头的每一分钟，都在替未来铺路。"),
                Line("别等风来，先把自己的帆撑开。"),
                Line("难走的路，通常才通向想去的地方。"),
                Line("再试一次，失败也会退后半步。"),
                Line("今天多走的一小步，是明天的底气。"),
                Line("把犹豫留在原地，带着决定出发。"),
                Line("清晨给的勇气，够用一整天。"),
                Line("别小看慢，慢也在往前。"),
                Line("你熬过的夜，会给清晨多一点亮。"),
                Line("先做起来，答案会追上来。"),
                Line("热爱的路，不怕起点小。"),
            ),
        ),
        Style(
            name = "每日一句英语",
            kicker = "DAILY ENGLISH",
            lines = listOf(
                Line("Keep the pace, even when the road is quiet.", "路静的时候，也别停下脚步。"),
                Line("A small start is still a start.", "小小的开始，也是开始。"),
                Line("Let today be enough.", "让今天，就够用了。"),
                Line("Steady hands make steady progress.", "手稳一点，步子就稳一点。"),
                Line("The quiet work still counts.", "安静做下的事，都算数。"),
                Line("Begin again, gently.", "温柔地，重新开始。"),
                Line("Leave room for a better tomorrow.", "给更好的明天，留一点位置。"),
                Line("You can restart without a reason.", "重新开始，不需要理由。"),
                Line("Slow is fine, as long as it is yours.", "慢一点没关系，只要是你的节奏。"),
                Line("Carry the light you have.", "带着你已有的那点光走。"),
                Line("Today's effort will speak tomorrow.", "今天的努力，明天会替你说话。"),
                Line("Keep going, quietly.", "安静地，继续走。"),
            ),
        ),
        Style(
            name = "极简日常",
            kicker = "每日一句",
            lines = listOf(
                Line("慢一点，也没关系。"),
                Line("先呼吸，再决定。"),
                Line("把今天过好，就很了不起。"),
                Line("留白也是一种安排。"),
                Line("不必时时发光。"),
                Line("此刻安静，刚刚好。"),
                Line("简单一点，轻一点。"),
                Line("做完一件，就很棒。"),
                Line("给自己一点余量。"),
                Line("今天也辛苦了。"),
                Line("日子慢慢来。"),
                Line("心放宽，路就宽。"),
            ),
        ),
        Style(
            name = "赛博霓虹",
            kicker = "// DAILY SIGNAL",
            lines = listOf(
                Line("别停产，你还在加载中。"),
                Line("信号微弱，身份仍在在线。"),
                Line("重启一下，系统说它还可以。"),
                Line("把焦虑缓存清空，再出发。"),
                Line("当前版本，仍能升级。"),
                Line("别急着退出，剧情还没加载完。"),
                Line("你的端口，正向未来开放。"),
                Line("错误重试，不算失败。"),
                Line("后台运行中，别急。"),
                Line("连接中，请保持热爱。"),
                Line("离线片刻，也是在线生活。"),
                Line("把卡顿留给昨天。"),
            ),
        ),
    )

    private const val PREFS_QUOTE = "daily_quote_widget"
    private const val KEY_THEME = "theme"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_QUOTE, Context.MODE_PRIVATE)

    private fun indexFor(epochDay: Long, size: Int): Int =
        ((epochDay % size) + size).toInt() % size

    /** 卡片底部显示真实当天日期，不用「点按换风格」或易被误读为日期的编号。 */
    private fun todayMeta(): String = SimpleDateFormat("M月d日 E", Locale.CHINA).format(Date())

    fun themeCount(): Int = STYLES.size

    fun currentTheme(context: Context): Int {
        val raw = prefs(context).getInt(KEY_THEME, 0)
        return ((raw % STYLES.size) + STYLES.size) % STYLES.size
    }

    fun currentThemeName(context: Context): String = STYLES[currentTheme(context)].name

    /** 点按卡片调用：五款风格循环切换，结果落本地 SharedPreferences。 */
    fun nextTheme(context: Context) {
        val next = (currentTheme(context) + 1) % STYLES.size
        prefs(context).edit().putInt(KEY_THEME, next).apply()
    }

    fun today(context: Context): Quote {
        val theme = currentTheme(context)
        val style = STYLES[theme]
        val idx = indexFor(LocalDate.now().toEpochDay(), style.lines.size)
        val line = style.lines[idx]
        return Quote(
            main = line.main,
            sub = line.sub,
            kicker = style.kicker,
            meta = todayMeta(),
        )
    }

    /** 供测试：指定日期与风格的文案。 */
    fun of(date: LocalDate, theme: Int = 0): Quote {
        val safeTheme = ((theme % STYLES.size) + STYLES.size) % STYLES.size
        val style = STYLES[safeTheme]
        val idx = indexFor(date.toEpochDay(), style.lines.size)
        val line = style.lines[idx]
        return Quote(line.main, line.sub, style.kicker, "${idx + 1}/${style.lines.size}")
    }
}
