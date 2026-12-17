package com.xiaoyu.trainlive.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.xiaoyu.trainlive.R
import java.io.File

/**
 * 配置备份页的界面控制器。
 * 逻辑由 ConfigBackup 提供（设计参考 FlymeStatusBarSizer，MIT，shenymo）。
 */
class BackupActivity : AppCompatActivity() {

    private lateinit var groupsBox: LinearLayout
    private val checks = mutableMapOf<String, CheckBox>()

    companion object {
        private const val REQ_PICK_BACKUP = 2001

        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, BackupActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_backup)
        groupsBox = findViewById(R.id.backup_groups)

        ConfigBackup.GROUPS.forEach { g ->
            val cb = CheckBox(this).apply {
                text = g.label
                isChecked = true
                setTextColor(resources.getColor(R.color.text_primary, theme))
                textSize = 14f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 20, 8, 20)
            }
            checks[g.prefName] = cb
            groupsBox.addView(cb)
        }

        findViewById<Button>(R.id.backup_export).setOnClickListener { export() }
        findViewById<Button>(R.id.backup_import).setOnClickListener { pickBackup() }
    }

    private fun selected(): Set<String> = checks.filter { it.value.isChecked }.keys

    private fun export() {
        val sel = selected()
        if (sel.isEmpty()) { toast("至少选一个分组"); return }
        val json = ConfigBackup.export(this, sel)
        runCatching {
            val dir = File(cacheDir, "backup").apply { mkdirs() }
            val name = "TrainLive-配置备份-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.CHINA).format(java.util.Date())}.json"
            val f = File(dir, name)
            f.writeText(json, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "TrainLive 配置备份")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享配置备份"))
        }.onFailure { toast("导出失败：${it.message ?: "未知错误"}") }
    }

    private fun pickBackup() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
        runCatching { startActivityForResult(Intent.createChooser(intent, "选择备份文件"), REQ_PICK_BACKUP) }
            .onFailure { toast("没有可用的文件选择器") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_BACKUP || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val raw = runCatching { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } }
            .getOrNull()
        if (raw.isNullOrBlank()) { toast("读取文件失败"); return }
        val names = try {
            ConfigBackup.inspect(raw)
        } catch (e: IllegalArgumentException) {
            toast(e.message ?: "备份文件格式不对")
            return
        }
        val labelMap = ConfigBackup.GROUPS.associate { it.prefName to it.label }
        val items = names.map { labelMap[it] ?: it }.toTypedArray()
        val checked = BooleanArray(items.size) { true }
        AlertDialog.Builder(this)
            .setTitle("恢复哪些分组？")
            .setMultiChoiceItems(items, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setNegativeButton("取消", null)
            .setPositiveButton("恢复") { _, _ ->
                val sel = names.filterIndexed { i, _ -> checked[i] }.toSet()
                if (sel.isEmpty()) { toast("没选分组"); return@setPositiveButton }
                val n = ConfigBackup.restore(this, raw, sel)
                toast("已恢复 $n 项配置，重启 App 后生效")
            }.show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
