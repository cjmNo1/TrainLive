package com.xiaoyu.trainlive.archive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.xiaoyu.trainlive.R
import java.io.File

/**
 * 通知归档浏览页。
 *
 * 出处与致谢：交互设计（按 App/日期/关键词筛选 + 详情 + 导出）参考开源项目
 * FlymeStatusBarSizer（作者 shenymo，MIT License，Copyright (c) 2026 shenymo）：
 * https://github.com/shenymo/FlymeStatusBarSizer
 * 本实现为独立 Kotlin 重写，详见 THIRD_PARTY_NOTICES.md。
 */
class ArchiveActivity : AppCompatActivity() {

    private lateinit var keyword: EditText
    private lateinit var day: EditText
    private lateinit var pkgSpinner: Spinner
    private lateinit var countView: TextView
    private lateinit var listView: LinearLayout
    private var allPackages = listOf<String>()
    private var selectedPkg = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_archive)
        title = "通知归档"

        keyword = findViewById(R.id.arch_keyword)
        day = findViewById(R.id.arch_day)
        pkgSpinner = findViewById(R.id.arch_pkg)
        countView = findViewById(R.id.arch_count)
        listView = findViewById(R.id.arch_list)

        NotificationArchive.init(this)
        refreshPackageSpinner()

        findViewById<Button>(R.id.arch_query).setOnClickListener { doQuery() }
        keyword.setOnEditorActionListener { _, _, _ -> doQuery(); true }
        findViewById<Button>(R.id.arch_clear).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("清空归档")
                .setMessage("将删除本机全部通知归档记录，不可恢复。确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    NotificationArchive.clear()
                    toast("已清空")
                    doQuery()
                }.show()
        }
        findViewById<TextView>(R.id.arch_export).setOnClickListener { export() }

        doQuery()
    }

    private fun refreshPackageSpinner() {
        val page = NotificationArchive.query(this, limit = 1)
        allPackages = page.packages
        val items = mutableListOf("全部应用") + allPackages.map { pkg ->
            // 尽量显示应用名，回退到包名
            runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        pkgSpinner.adapter = adapter
        pkgSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                selectedPkg = if (pos == 0) "" else allPackages.getOrNull(pos - 1) ?: ""
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun doQuery() {
        val pkgs = if (selectedPkg.isBlank()) emptySet() else setOf(selectedPkg)
        val page = NotificationArchive.query(
            this,
            packages = pkgs,
            day = day.text.toString().trim(),
            keyword = keyword.text.toString().trim(),
            limit = 300,
        )
        countView.text = "共 ${page.total} 条${if (page.rows.size >= 300) "（仅显示最近 300 条）" else ""} · 保留 ${NotificationArchive.KEEP_DAYS} 天"
        listView.removeAllViews()
        if (page.rows.isEmpty()) {
            val tv = TextView(this).apply {
                text = "（暂无记录）\n\n收到任意通知后会自动留底，无需 Root。回来点「查询」即可。"
                setTextColor(resources.getColor(R.color.text_secondary, theme))
                textSize = 13f
                setPadding(8, 40, 8, 8)
            }
            listView.addView(tv)
            return
        }
        page.rows.forEach { row -> listView.addView(buildRow(row)) }
    }

    private fun buildRow(row: NotificationArchive.Row): View {
        val card = TextView(this).apply {
            val app = row.appLabel.ifBlank { row.packageName }
            text = buildString {
                append("${NotificationArchive.shortTime(row.time)}  ")
                append("[$app]  ").append(NotificationArchive.eventLabel(row.eventType)).append('\n')
                val body = row.summary.trim()
                append(body.take(160))
                if (body.length > 160) append("…")
            }
            setTextColor(resources.getColor(R.color.text_primary, theme))
            textSize = 13f
            setBackgroundResource(R.drawable.bg_card)
            setPadding(28, 28, 28, 28)
            setOnClickListener { showDetail(row.id) }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lp.bottomMargin = 10
        card.layoutParams = lp
        return card
    }

    private fun showDetail(id: Long) {
        val detail = NotificationArchive.detail(id)
        val tv = TextView(this).apply {
            text = detail
            setTextColor(resources.getColor(R.color.text_primary, theme))
            textSize = 13f
            setPadding(48, 40, 48, 40)
        }
        val scroll = androidx.core.widget.NestedScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("通知详情")
            .setView(scroll)
            .setPositiveButton("复制") { _, _ -> copy(detail); toast("已复制") }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun export() {
        val json = NotificationArchive.exportJson(this)
        if (json == "[]") { toast("归档为空，无需导出"); return }
        runCatching {
            val dir = File(cacheDir, "archive").apply { mkdirs() }
            val name = "TrainLive-通知归档-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.CHINA).format(java.util.Date())}.json"
            val f = File(dir, name)
            f.writeText(json, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享通知归档"))
        }.onFailure { toast("导出失败：${it.message ?: "未知错误"}") }
    }

    private fun copy(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("通知详情", text))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, ArchiveActivity::class.java))
    }
}
