package com.xiaoyu.trainlive

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.xiaoyu.trainlive.capture.ScreenReaderService
import com.xiaoyu.trainlive.capture.TripNotificationListener

/**
 * 引导结束后的权限向导。
 *
 * 把原来散在「状态」页里的三项授权挪到开箱流程里：进来先逐项检查，
 * 缺哪项就引导去开哪项，开完回到本页自动进入下一项，全部完成后再进主界面。
 * 已经授权过的项不会重复问；用户也可以跳过，之后仍能在状态页补开。
 */
class PermissionGuideActivity : AppCompatActivity() {

    private data class Step(
        val title: String,
        val rowId: Int,
        val stateId: Int,
        val numId: Int,
        val granted: () -> Boolean,
        val launch: () -> Unit,
    )

    private lateinit var steps: List<Step>
    private var pending = mutableListOf<Step>()
    private var index = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        steps = buildSteps()
        pending = steps.filterNot { it.granted() }.toMutableList()
        if (pending.isEmpty()) {
            enterMain()
            return
        }

        setContentView(R.layout.activity_permission_guide)
        findViewById<View>(R.id.guide_primary).setOnClickListener {
            if (pending.isEmpty()) return@setOnClickListener
            pending[index].launch()
        }
        findViewById<View>(R.id.guide_skip).setOnClickListener { enterMain() }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (pending.isEmpty()) return
        // 从系统设置页/权限弹窗回来，重新判一次当前项
        if (pending[index].granted()) {
            index++
            if (index >= pending.size) {
                enterMain()
                return
            }
            render()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        enterMain()
    }

    private fun buildSteps(): List<Step> {
        val list = mutableListOf<Step>()

        list += Step(
            title = "日历",
            rowId = R.id.guide_row_calendar,
            stateId = R.id.guide_state_calendar,
            numId = R.id.guide_num_calendar,
            granted = { has(Manifest.permission.READ_CALENDAR) },
            launch = { requestPerm(Manifest.permission.READ_CALENDAR) },
        )

        if (Build.VERSION.SDK_INT >= 33) {
            list += Step(
                title = "通知权限",
                rowId = R.id.guide_row_postnotif,
                stateId = R.id.guide_state_postnotif,
                numId = R.id.guide_num_postnotif,
                granted = { has(Manifest.permission.POST_NOTIFICATIONS) },
                launch = { requestPerm(Manifest.permission.POST_NOTIFICATIONS) },
            )
        } else {
            findViewById<View>(R.id.guide_row_postnotif)?.visibility = View.GONE
        }

        list += Step(
            title = "通知使用权",
            rowId = R.id.guide_row_listener,
            stateId = R.id.guide_state_listener,
            numId = R.id.guide_num_listener,
            granted = { hasNotificationListener() },
            launch = {
                runCatching {
                    startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                }.onFailure { enterMain() }
            },
        )

        list += Step(
            title = "无障碍识屏",
            rowId = R.id.guide_row_a11y,
            stateId = R.id.guide_state_a11y,
            numId = R.id.guide_num_a11y,
            granted = { hasAccessibility() },
            launch = {
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure { enterMain() }
            },
        )

        list += Step(
            title = "定位权限",
            rowId = R.id.guide_row_location,
            stateId = R.id.guide_state_location,
            numId = R.id.guide_num_location,
            granted = {
                has(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    has(Manifest.permission.ACCESS_COARSE_LOCATION)
            },
            launch = {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                    43,
                )
            },
        )
        return list
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 定位授权 dialog 关闭后 onResume 会走 granted() 判定并自动进入下一项；
        // 这里只负责在全部结束时立刻拉一次真实天气（不阻塞向导流程）。
        if (requestCode == 43 && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            (application as TrainLiveApp).refreshClockWeather()
        }
    }

    private fun has(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestPerm(permission: String) {
        ActivityCompat.requestPermissions(this, arrayOf(permission), 42)
    }

    private fun hasNotificationListener(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
        val cn = ComponentName(this, TripNotificationListener::class.java).flattenToString()
        return flat.split(":").any { it.equals(cn, ignoreCase = true) } || flat.contains(packageName)
    }

    private fun hasAccessibility(): Boolean {
        val flat = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        val cn = ComponentName(this, ScreenReaderService::class.java).flattenToString()
        return flat.split(":").any { it.equals(cn, ignoreCase = true) }
    }

    /** 高亮当前项、把已开的项打勾，主按钮写清楚下一步要开什么 */
    private fun render() {
        if (pending.isEmpty()) return
        steps.forEach { step ->
            val row = findViewById<View>(step.rowId) ?: return@forEach
            val state = findViewById<TextView>(step.stateId) ?: return@forEach
            val num = findViewById<TextView>(step.numId) ?: return@forEach
            val pos = pending.indexOf(step)
            if (pos < 0) return@forEach

            if (pos < index) {
                row.setBackgroundResource(R.drawable.bg_about_action)
                state.text = "已开启"
                state.setTextColor(0xFF0E9F6E.toInt())
                num.text = "✓"
                num.setTextColor(0xFF0E9F6E.toInt())
            } else if (pos == index) {
                row.setBackgroundResource(R.drawable.bg_about_action)
                state.text = "当前"
                state.setTextColor(0xFF2E7BF6.toInt())
                num.setTextColor(0xFF2E7BF6.toInt())
            } else {
                row.setBackgroundResource(0)
                state.text = "待开启"
                state.setTextColor(0xFF9AA0A8.toInt())
                num.setTextColor(0xFF2E7BF6.toInt())
            }
        }
        findViewById<TextView>(R.id.guide_primary).text = "去开启 ${pending[index].title}"
    }

    private fun enterMain() {
        val intent = Intent(this, MainActivity::class.java)
            .putExtra("open_status", true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        startActivity(intent)
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }
}
