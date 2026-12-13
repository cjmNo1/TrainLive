package com.uinnova.trainlive

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 崩溃页：跑在 :crash 独立进程里。
 * 只做一件事 —— 把堆栈显示出来并支持复制，方便用户截图反馈。
 */
class CrashActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRACE = "trace"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crash)

        val trace = intent.getStringExtra(EXTRA_TRACE).orEmpty().ifBlank { "（没有拿到堆栈）" }
        findViewById<TextView>(R.id.crash_text).text = trace

        findViewById<Button>(R.id.crash_copy).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("TrainLive crash", trace))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.crash_close).setOnClickListener {
            finish()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}
