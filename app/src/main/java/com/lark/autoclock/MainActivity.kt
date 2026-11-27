package com.lark.autoclock

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.*
import androidx.lifecycle.lifecycleScope

import android.app.KeyguardManager
import android.app.NotificationManager
import android.os.PowerManager
import android.provider.Settings
import android.graphics.Typeface
import android.text.Html
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.app.TimePickerDialog
import java.io.File
import java.util.Locale
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.lark.autoclock.scheduler.ClockScheduler
import com.lark.autoclock.utils.ClockOutTransitionPolicy
import com.lark.autoclock.utils.LocalScheduleManager
import com.lark.autoclock.utils.TimeValidator

class MainActivity : AppCompatActivity() {
    private val PREFS_NAME = ClockScheduler.PREFS_NAME
    private val KEY_BATTERY_PROMPTED = "battery_prompted"
    private val KEY_LOCKSCREEN_PROMPTED = "lockscreen_prompted"
    private val KEY_FULL_SCREEN_PROMPTED = "full_screen_prompted"
    private val KEY_OVERLAY_PROMPTED = "overlay_prompted"
    private val KEY_ALARM_PROMPTED = "alarm_prompted"
    private val KEY_KEEPALIVE_ENABLED = ClockScheduler.KEY_KEEPALIVE_ENABLED
    private val KEY_AUTOSTART_CONFIGURED = "autostart_configured"
    private var pendingAutostartCheck = false

    // 视图控件缓存（消除 onResume 高频刷新时的 View 树重复遍历）
    private val btnScheduleTasks by lazy { findViewById<MaterialButton>(R.id.btn_schedule_tasks) }
    private val cardGlobalStatus by lazy { findViewById<MaterialCardView>(R.id.card_global_status) }
    private val tvGlobalStatus by lazy { findViewById<TextView>(R.id.tv_global_status) }
    private val tvGlobalStatusDesc by lazy { findViewById<TextView>(R.id.tv_global_status_desc) }
    private val layoutStatusChips by lazy { findViewById<View>(R.id.layout_status_chips) }
    private val chipMorning by lazy { findViewById<TextView>(R.id.chip_morning) }
    private val chipAfternoon by lazy { findViewById<TextView>(R.id.chip_afternoon) }
    private val tvAccessibilityStatus by lazy { findViewById<TextView>(R.id.tv_status_accessibility) }
    private val tvBatteryStatus by lazy { findViewById<TextView>(R.id.tv_status_battery) }
    private val tvOverlayStatus by lazy { findViewById<TextView>(R.id.tv_status_overlay) }
    private val tvAlarmStatus by lazy { findViewById<TextView>(R.id.tv_status_alarm) }
    private val tvAutostartStatus by lazy { findViewById<TextView>(R.id.tv_status_autostart) }
    private val tvSubtitleConfigTime by lazy { findViewById<TextView>(R.id.tv_subtitle_config_time) }
    private val tvSubtitleExceptions by lazy { findViewById<TextView>(R.id.tv_subtitle_exceptions) }
    // 主界面下班开关引用，供 onResume 重新同步勾选态
    private var clockOutSwitch: com.google.android.material.switchmaterial.SwitchMaterial? = null
    // Suggestion #12：父行引用留存，onResume/弹窗回填时需同步刷新 TalkBack 播报的 contentDescription
    private var clockOutRow: View? = null
    // S#7：保活行父引用留存，onResume/点击时需同步刷新 TalkBack 播报的 contentDescription
    private var keepaliveRow: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 请求 Android 13+ 通知权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        // 恢复前台保活服务（如果用户之前已开启）
        if (getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_KEEPALIVE_ENABLED, false)) {
            androidx.core.content.ContextCompat.startForegroundService(
                this,
                Intent(this, com.lark.autoclock.service.KeepAliveService::class.java)
            )
        }

        // 注册 WorkManager 每日闹钟健康检查（异构兜底，KEEP 策略下幂等）
        com.lark.autoclock.scheduler.AlarmHealthCheckWorker.enqueue(this)

        // 1. 跳转无障碍设置 / 自动开启（含 Thread.sleep 的 toggle 逻辑必须异步执行，避免主线程卡顿）
        findViewById<View>(R.id.btn_enable_accessibility).setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = com.lark.autoclock.utils.AccessibilityAutoEnableUtil
                    .autoEnableAccessibilityService(this@MainActivity)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        Toast.makeText(this@MainActivity, getString(R.string.toast_adb_auto_enabled), Toast.LENGTH_SHORT).show()
                        updateStatusAndPermissionsUI()
                    } else {
                        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        startActivity(intent)
                    }
                }
            }
        }

        // 2. 测试亮屏与解锁
        findViewById<Button>(R.id.btn_test_unlock).setOnClickListener {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                Toast.makeText(this, getString(R.string.toast_need_exact_alarm_test), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            Toast.makeText(this, getString(R.string.toast_lock_screen_countdown), Toast.LENGTH_LONG).show()

            val intent = Intent(this, com.lark.autoclock.scheduler.ClockActionReceiver::class.java).apply {
                // 显式注入类型与来源，让 ClockActionReceiver 的链路日志可追踪，避免输出「未知（来源: 未知）」
                putExtra(Constants.EXTRA_CLOCK_TYPE, "测试")
                putExtra(Constants.EXTRA_ALARM_SOURCE, "测试解锁按钮")
            }
            val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            } else {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = android.app.PendingIntent.getBroadcast(this, 999, intent, pendingFlags)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    android.app.AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 10000,
                    pendingIntent
                )
            } else {
                alarmManager.setExact(
                    android.app.AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 10000,
                    pendingIntent
                )
            }
        }

        // 3. 单独测试飞书打卡
        findViewById<Button>(R.id.btn_test_clock_in).setOnClickListener {
            if (!com.lark.autoclock.utils.AccessibilityAutoEnableUtil.isServiceEnabledInSettings(this)) {
                Toast.makeText(this, getString(R.string.toast_test_no_accessibility), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            Toast.makeText(this, getString(R.string.toast_test_clock_starting), Toast.LENGTH_SHORT).show()
            val service = com.lark.autoclock.service.AutoClockAccessibilityService.instance
            if (service != null) {
                service.startClockIn("测试")
            } else {
                Toast.makeText(this, getString(R.string.toast_accessibility_not_connected), Toast.LENGTH_LONG).show()
            }
        }

        // 4. 激活正式任务
        btnScheduleTasks.setOnClickListener {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                Toast.makeText(this, getString(R.string.toast_need_exact_alarm_activate), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            
            ClockScheduler.scheduleDailySetup(this)
            Toast.makeText(this, getString(R.string.toast_guard_started), Toast.LENGTH_LONG).show()

            val status = com.lark.autoclock.utils.LocalScheduleManager.getTodayWorkdayStatus(this)
            if (status == com.lark.autoclock.utils.LocalScheduleManager.WorkdayStatus.WORKDAY) {
                ClockScheduler.scheduleTodayClockActions(this)
                Toast.makeText(this, getString(R.string.toast_today_scheduled), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.toast_today_rest), Toast.LENGTH_SHORT).show()
            }
            updateStatusAndPermissionsUI()
        }

        // 5. 查看打卡日志
        findViewById<View>(R.id.btn_view_logs).setOnClickListener {
            showLogsDialog()
        }

        // 6. 配置随机打卡时间段
        findViewById<View>(R.id.btn_config_time).setOnClickListener {
            showTimeConfigDialog()
        }

        findViewById<View>(R.id.btn_manage_exceptions).setOnClickListener {
            showExceptionsDialog()
        }

        // 7. 自启动权限管理
        findViewById<View>(R.id.btn_auto_start).setOnClickListener {
            handleAutoStartClick()
        }

        // 8. 电池优化管理
        findViewById<View>(R.id.btn_battery_optimization).setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        // 9. 前台保活通知开关（第二层保活，遇打卡遗漏时手动开启）
        // 已重构为与权限行一致的 Switch 列表项：Switch 本身不可点（XML clickable=false），
        // 点击事件完全由外层 keepAliveRow 统一分发，开关仅作为状态展示，避免双监听语义重叠
        val keepAliveRow = findViewById<View>(R.id.btn_keepalive)
        keepaliveRow = keepAliveRow // S#7：留存父行引用，供 onResume/点击时刷新 TalkBack 播报
        val keepAliveSwitch = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.switch_keepalive)
        keepAliveSwitch.isChecked = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_KEEPALIVE_ENABLED, false)
        updateKeepaliveRowDescription(keepAliveRow, keepAliveSwitch.isChecked) // S#7：初始化时设置 contentDescription
        val toggleKeepAlive = {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val newState = !prefs.getBoolean(KEY_KEEPALIVE_ENABLED, false)
            prefs.edit().putBoolean(KEY_KEEPALIVE_ENABLED, newState).apply()
            keepAliveSwitch.isChecked = newState
            updateKeepaliveRowDescription(keepAliveRow, newState) // S#7：点击时刷新 TalkBack 播报

            if (newState) {
                androidx.core.content.ContextCompat.startForegroundService(
                    this,
                    Intent(this, com.lark.autoclock.service.KeepAliveService::class.java)
                )
                // 联动预警：无障碍服务未连接时给出明确警示，避免只开保活却无法打卡
                if (com.lark.autoclock.service.AutoClockAccessibilityService.instance == null) {
                    Toast.makeText(this, getString(R.string.toast_keepalive_no_accessibility), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, getString(R.string.toast_keepalive_on), Toast.LENGTH_LONG).show()
                }
            } else {
                stopService(Intent(this, com.lark.autoclock.service.KeepAliveService::class.java))
                Toast.makeText(this, getString(R.string.toast_keepalive_off), Toast.LENGTH_SHORT).show()
            }
        }
        keepAliveRow.setOnClickListener { toggleKeepAlive() }

        // 9.5 下班打卡独立开关（与保活开关同构：父行 btn_clockout 承接点击，Switch 仅展示）
        bindClockOutSwitch()

        // 10. 悬浮窗权限行：点击整行直接跳转授权页（原为纯展示行，状态异常时点击无反应）
        findViewById<View>(R.id.layout_overlay).setOnClickListener {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.toast_overlay_permission), Toast.LENGTH_LONG).show()
            }
        }

        // 11. 精确闹钟权限行：点击整行直接跳转授权页
        findViewById<View>(R.id.layout_alarm).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    // 部分国产 ROM 拦截精确闹钟授权页，回退到应用详情页
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            } else {
                Toast.makeText(this, getString(R.string.toast_alarm_not_needed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleAutoStartClick() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val isConfigured = prefs.getBoolean(KEY_AUTOSTART_CONFIGURED, false)
        if (isConfigured) {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.dialog_title_autostart_manage))
                .setMessage(getString(R.string.dialog_msg_autostart_manage))
                .setPositiveButton(getString(R.string.dialog_btn_autostart_reopen)) { _, _ ->
                    openAutoStartSettings()
                }
                .setNeutralButton(getString(R.string.dialog_btn_autostart_reset)) { _, _ ->
                    prefs.edit().putBoolean(KEY_AUTOSTART_CONFIGURED, false).apply()
                    Toast.makeText(this, getString(R.string.toast_autostart_reset), Toast.LENGTH_SHORT).show()
                    updateStatusAndPermissionsUI()
                }
                .setNegativeButton(getString(R.string.dialog_btn_cancel), null)
                .show()
        } else {
            openAutoStartSettings()
        }
    }

    /**
     * 跳转至国产 ROM 的自启动管理页面
     */
    private fun openAutoStartSettings() {
        pendingAutostartCheck = true

        val intents = arrayOf(
            Intent().setComponent(android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(android.content.ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(android.content.ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")),
            Intent().setComponent(android.content.ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(android.content.ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")),
            Intent().setComponent(android.content.ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")),
            Intent().setComponent(android.content.ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")),
            Intent().setComponent(android.content.ComponentName("com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC"))
        )

        var success = false
        for (intent in intents) {
            try {
                if (packageManager.resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    success = true
                    break
                }
            } catch (e: Exception) {
                // Ignore and try next
            }
        }

        if (!success) {
            Toast.makeText(this, getString(R.string.toast_autostart_failed), Toast.LENGTH_LONG).show()
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
    }

    /**
     * 用户从外部设置返回后，弹窗确认自启动权限是否已开启
     */
    private fun checkAutostartAfterReturn() {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_autostart_confirm))
            .setMessage(getString(R.string.dialog_msg_autostart_confirm))
            .setPositiveButton(getString(R.string.dialog_btn_autostart_enabled)) { _, _ ->
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().putBoolean(KEY_AUTOSTART_CONFIGURED, true).apply()
                Toast.makeText(this, getString(R.string.toast_autostart_configured), Toast.LENGTH_SHORT).show()
                updateStatusAndPermissionsUI()
            }
            .setNegativeButton(getString(R.string.dialog_btn_autostart_later), null)
            .show()
    }

    private fun showExceptionsDialog() {
        val exceptions = com.lark.autoclock.utils.LocalScheduleManager.getAllExceptions(this)
        val sortedKeys = exceptions.keys.sortedDescending()
        val items = sortedKeys.map { date ->
            val type = if (exceptions[date] == "WORK") getString(R.string.exception_type_work_short) else getString(R.string.exception_type_rest_short)
            "$date  -  $type"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_exceptions))
            .setItems(items) { _, which ->
                val date = sortedKeys[which]
                MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.dialog_title_delete_exception))
                    .setMessage(getString(R.string.dialog_msg_delete_exception, date))
                    .setPositiveButton(getString(R.string.dialog_btn_delete)) { _, _ ->
                        com.lark.autoclock.utils.LocalScheduleManager.removeException(this, date)
                        updateConfigPreviews()
                        updateStatusAndPermissionsUI()
                        showExceptionsDialog() // 刷新
                    }
                    .setNegativeButton(getString(R.string.dialog_btn_cancel), null)
                    .show()
            }
            .setPositiveButton(getString(R.string.dialog_btn_add_exception)) { _, _ ->
                val calendar = java.util.Calendar.getInstance()
                android.app.DatePickerDialog(this, { _, year, month, dayOfMonth ->
                    val dateStr = String.format(Locale.getDefault(), "%04d-%02d-%02d", year, month + 1, dayOfMonth)
                    MaterialAlertDialogBuilder(this)
                        .setTitle(getString(R.string.dialog_title_set_status, dateStr))
                        .setItems(arrayOf(getString(R.string.exception_type_work), getString(R.string.exception_type_rest))) { _, which ->
                            val isWork = which == 0
                            com.lark.autoclock.utils.LocalScheduleManager.addException(this, dateStr, isWork)
                            Toast.makeText(this, getString(R.string.toast_exception_added), Toast.LENGTH_SHORT).show()
                            updateConfigPreviews()
                            updateStatusAndPermissionsUI()
                            showExceptionsDialog() // 刷新
                        }
                        .show()
                }, calendar.get(java.util.Calendar.YEAR), calendar.get(java.util.Calendar.MONTH), calendar.get(java.util.Calendar.DAY_OF_MONTH)).show()
            }
            .setNegativeButton(getString(R.string.dialog_btn_close), null)
            .show()
    }

    // ... (secure warning methods) ...

    /**
     * 安全锁屏无法被普通应用自动绕过，必须提前提示用户。
     */
    private fun showSecureLockscreenWarning() {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_title_lockscreen_warning))
            .setMessage(getString(R.string.dialog_msg_lockscreen_warning))
            .setPositiveButton(getString(R.string.dialog_btn_go_lockscreen_settings)) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                } catch (e: Exception) {
                    Toast.makeText(this, getString(R.string.toast_lock_screen_manual), Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(getString(R.string.dialog_btn_got_it), null)
            .show()
    }

    /**
     * Android 14+ 可能默认关闭普通应用的全屏通知能力。
     */
    private fun requestFullScreenIntentPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Toast.makeText(this, getString(R.string.toast_full_screen_notification), Toast.LENGTH_LONG).show()
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        }
    }

    /**
     * 请求关闭电池优化（Android 6.0+），在 OPPO/ColorOS 上极其关键
     */
    private fun requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val packageName = packageName
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    intent.data = Uri.parse("package:$packageName")
                    startActivity(intent)
                } catch (e: Exception) {
                    // 部分国产 ROM 拦截了这个 Intent，直接跳转应用详情
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    intent.data = Uri.parse("package:$packageName")
                    startActivity(intent)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 实时更新各个卡片上的权限状态和顶部服务状态看板
        updateStatusAndPermissionsUI()
        // 刷新设置项当前值副标题预览，无需点进弹窗即可确认生效规则
        updateConfigPreviews()

        // 弹窗内可能改过下班开关，回主界面重新同步开关勾选态，避免串状态
        syncClockOutSwitch()

        // 检查自启动设置返回后的确认弹窗
        if (pendingAutostartCheck) {
            pendingAutostartCheck = false
            checkAutostartAfterReturn()
            return
        }

        // 每次回到主界面都检查一次电池优化状态，但使用 SharedPreferences 避免无限弹窗
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val hasPrompted = prefs.getBoolean(KEY_BATTERY_PROMPTED, false)
            val hasLockscreenPrompted = prefs.getBoolean(KEY_LOCKSCREEN_PROMPTED, false)
            val hasFullScreenPrompted = prefs.getBoolean(KEY_FULL_SCREEN_PROMPTED, false)
            val hasOverlayPrompted = prefs.getBoolean(KEY_OVERLAY_PROMPTED, false)
            val hasAlarmPrompted = prefs.getBoolean(KEY_ALARM_PROMPTED, false)

            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (keyguardManager.isKeyguardSecure && !hasLockscreenPrompted) {
                prefs.edit().putBoolean(KEY_LOCKSCREEN_PROMPTED, true).apply()
                showSecureLockscreenWarning()
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (!notificationManager.canUseFullScreenIntent() && !hasFullScreenPrompted) {
                    prefs.edit().putBoolean(KEY_FULL_SCREEN_PROMPTED, true).apply()
                    requestFullScreenIntentPermission()
                    return
                }
            }

            if (!pm.isIgnoringBatteryOptimizations(packageName) && !hasPrompted) {
                prefs.edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()
                requestIgnoreBatteryOptimization()
                return // 串行处理：跳出，等用户返回再检查下一个
            }
            
            // 检查悬浮窗权限（用于后台启动 Activity 唤醒屏幕）。
            // 必须有 prompted 标记：若用户在授权页点「返回」拒绝授权，无标记时 onResume
            // 会立即再次拉起授权页，形成无法停留在主界面的死循环跳转。
            // 拒绝后不再自动打扰，用户仍可通过权限列表行（layout_overlay）手动跳转。
            if (!Settings.canDrawOverlays(this) && !hasOverlayPrompted) {
                prefs.edit().putBoolean(KEY_OVERLAY_PROMPTED, true).apply()
                Toast.makeText(this, getString(R.string.toast_overlay_permission), Toast.LENGTH_LONG).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                return // 串行处理：跳出，等用户返回再检查下一个
            }

            // 检查 Android 12+ 精确闹钟权限（同理需要 prompted 标记防死循环，拒绝后可走 layout_alarm 行手动跳转）
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val alarmManager = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                if (!alarmManager.canScheduleExactAlarms() && !hasAlarmPrompted) {
                    prefs.edit().putBoolean(KEY_ALARM_PROMPTED, true).apply()
                    Toast.makeText(this, getString(R.string.toast_exact_alarm_permission), Toast.LENGTH_LONG).show()
                    try {
                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                        return // 串行处理：跳出，等用户返回再检查下一个
                    } catch (e: Exception) {
                        android.util.Log.e("AutoClock", "跳转精确闹钟设置失败: ${e.message}")
                    }
                }
            }
        }
    }

    private fun showLogsDialog() {
        val logFile = File(filesDir, "clock_log.txt")
        if (!logFile.exists() || logFile.length() == 0L) {
            Toast.makeText(this, getString(R.string.toast_no_logs), Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            // plainLog 用于「一键复制全部」，与 HTML 渲染版本同源，避免二次文件 IO
            var plainLog = ""
            val logs = try {
                val lines = logFile.readLines().takeLast(100).reversed()
                plainLog = lines.joinToString("\n\n")
                lines.joinToString("<br><br>") { line ->
                    val escaped = android.text.Html.escapeHtml(line)
                    when {
                        line.contains("✅") -> "<font color='#34A853'>$escaped</font>"
                        line.contains("⚠️") -> "<font color='#EA4335'>$escaped</font>"
                        line.contains("❌") -> "<font color='#EA4335'>$escaped</font>"
                        else -> escaped
                    }
                }
            } catch (e: Exception) {
                getString(R.string.toast_read_log_failed, e.message)
            }

            withContext(Dispatchers.Main) {
                val spannedLog: Spanned = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    Html.fromHtml(logs, Html.FROM_HTML_MODE_COMPACT)
                } else {
                    @Suppress("DEPRECATION")
                    Html.fromHtml(logs)
                }

                val scrollView = ScrollView(this@MainActivity).apply {
                    setPadding(0, 20, 0, 20)
                }
                val textView = TextView(this@MainActivity).apply {
                    text = spannedLog
                    setPadding(50, 20, 50, 40)
                    textSize = 13f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setLineSpacing(10f, 1.2f)
                    setTextColor(getColor(R.color.log_text_gray))
                    setTextIsSelectable(true)  // 允许用户长按选择并复制日志文字
                }
                scrollView.addView(textView)

                // 底部「一键复制全部」：比长按拖选更友好的排查体验
                val copyButton = android.widget.Button(this@MainActivity).apply {
                    text = getString(R.string.dialog_btn_copy_logs)
                    isAllCaps = false
                    setOnClickListener {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(
                            android.content.ClipData.newPlainText(
                                getString(R.string.dialog_title_logs), plainLog
                            )
                        )
                        Toast.makeText(this@MainActivity, getString(R.string.toast_logs_copied), Toast.LENGTH_SHORT).show()
                    }
                }
                val container = android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                }
                container.addView(
                    scrollView,
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                )
                container.addView(
                    copyButton,
                    android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(16, 0, 16, 16) }
                )

                val titleView = TextView(this@MainActivity).apply {
                    text = getString(R.string.dialog_title_logs)
                    textSize = 20f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(getColor(R.color.text_dark))
                    setPadding(50, 50, 50, 10)
                }

                MaterialAlertDialogBuilder(this@MainActivity)
                    .setCustomTitle(titleView)
                    .setView(container)
                    .setPositiveButton(getString(R.string.dialog_btn_close), null)
                    .setNeutralButton(getString(R.string.dialog_btn_clear_logs)) { _, _ ->
                        lifecycleScope.launch {
                            val deleted = com.lark.autoclock.utils.LogUtil.clearLog(this@MainActivity)
                            if (deleted) {
                                Toast.makeText(this@MainActivity, getString(R.string.toast_logs_cleared), Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .show()
            }
        }
    }

    /**
     * 下班打卡主界面独立开关接线（严格参照前台保活开关样板）。
     * Switch 本身不可点（XML clickable=false/focusable=false），点击由父行 btn_clockout 分发；
     * Kotlin 侧不给 Switch 加 setOnClickListener，避免双触发。
     */
    private fun bindClockOutSwitch() {
        val row = findViewById<View>(R.id.btn_clockout)
        val sw = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.switch_clockout)
        clockOutSwitch = sw
        clockOutRow = row
        val initialState = LocalScheduleManager.isClockOutEnabled(this)
        sw.isChecked = initialState
        updateClockOutRowDescription(row, initialState)
        row.setOnClickListener {
            // Critical #1：旧值快照 + 跃迁判定走 ClockOutTransitionPolicy，与弹窗路径共享同一契约，
            // 保证「无变更」情况（理论不应发，但防未来重入分发改为直接写当前值）不会误拆上班重试链。
            val wasEnabled = LocalScheduleManager.isClockOutEnabled(this)
            val newState = !wasEnabled
            // setClockOutEnabled 内部仅在真正跃迁时落盘并写调度日志（S8：热路径不再刷日志）
            LocalScheduleManager.setClockOutEnabled(this, newState)
            sw.isChecked = newState
            updateClockOutRowDescription(row, newState)

            val todayStatus = LocalScheduleManager.getTodayWorkdayStatus(this)
            // Critical 1（五轮）：decision 改为可空，区分「未排班/未跃迁」与真实 SKIP
            var decision: ClockScheduler.ArmDecision? = null
            if (ClockOutTransitionPolicy.shouldScheduleOnTransition(wasEnabled, newState)) {
                // OFF→ON 跃迁：
                // - 工作日：只重排今日下班 1002（armClockOutToday），绝不触碰上班 1001；
                //   armClockOutToday 内部已用下班专用函数补排下一工作日 1002（completed/permission/COMPENSATE降级/SKIP 均自愈）。
                // - RESTDAY：走 scheduleNextWorkdayClockInInAdvance 补排下一工作日 1001+1002，
                //   避免依赖下一次 00:30 DailySetup 被 Doze 吞掉造成永久漏排。
                if (todayStatus == LocalScheduleManager.WorkdayStatus.WORKDAY) {
                    // W#1：UI 手动开启不允许即时补打卡（allowCompensate=false），时段已过则降级到下一工作日
                    // S#9：捕获返回值，用于 Toast 文案选择
                    decision = ClockScheduler.armClockOutToday(this, allowCompensate = false)
                    // Warning #3（四轮）+ S#5：重复补排已删除——armClockOutToday 内部已改用
                    // scheduleNextWorkdayClockOutInAdvance 自愈（completed/permission/COMPENSATE降级/SKIP 兜底），
                    // 外部不再补调，避免同一次点击双抽双覆盖。
                } else {
                    // RESTDAY OFF→ON：补排下一工作日 1001+1002（符合「休息日开启重排下一工作日 1001+1002」既有承诺）
                    ClockScheduler.scheduleNextWorkdayClockInInAdvance(this)
                    decision = ClockScheduler.ArmDecision.NEXT_WORKDAY
                }
            } else if (ClockOutTransitionPolicy.shouldCancelOnTransition(wasEnabled, newState)) {
                // ON→OFF 跃迁：撤销当日与已预排的下一工作日 1002 及下班重试链；休息日同样需撤销，故不依赖 WORKDAY
                ClockScheduler.cancelClockOutAlarms(this)
            }

            // Critical 1（五轮）：Toast 文案按「开关方向 + 工作日/休息日 + decision」三维度统一选择，
            // 抽纯函数 resolveClockOutToastKey 解耦 R.string 依赖，单测可钉死真值表。
            val isWorkday = todayStatus == LocalScheduleManager.WorkdayStatus.WORKDAY
            val toastKey = ClockScheduler.resolveClockOutToastKey(newState, isWorkday, decision)
            val toastRes = when (toastKey) {
                ClockScheduler.ClockOutToastKey.OFF -> R.string.toast_clockout_off
                ClockScheduler.ClockOutToastKey.ON_REST -> R.string.toast_clockout_on_rest
                ClockScheduler.ClockOutToastKey.ON_WORKDAY_SCHEDULE -> R.string.toast_clockout_on_workday
                ClockScheduler.ClockOutToastKey.ON_WORKDAY_PASSED -> R.string.toast_clockout_on_workday_passed
            }
            Toast.makeText(this, getString(toastRes), Toast.LENGTH_LONG).show()

            updateStatusAndPermissionsUI()
            updateConfigPreviews()
        }
    }

    /** onResume 重新同步主界面开关勾选态与无障碍播报文案（弹窗内可能已改过状态；Dialog 关闭后 onResume 也会刷新，此处主动刷新是为消除 dismiss→onResume 间短暂陈旧） */
    private fun syncClockOutSwitch() {
        val enabled = LocalScheduleManager.isClockOutEnabled(this)
        clockOutSwitch?.isChecked = enabled
        clockOutRow?.let { updateClockOutRowDescription(it, enabled) }
        // S#7：onResume 同步刷新保活行 contentDescription
        keepaliveRow?.let { updateKeepaliveRowDescription(it, getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_KEEPALIVE_ENABLED, false)) }
    }

    /**
     * Suggestion #12：btn_clockout 行整体承载 clickable，Switch 只是视觉组件（clickable=false/focusable=false）；
     * TalkBack 用户点击行时仅播报标题不含开关状态，因此行级 contentDescription 必须随状态刷新。
     */
    private fun updateClockOutRowDescription(row: View, enabled: Boolean) {
        row.contentDescription = getString(
            if (enabled) R.string.card_clockout_desc_on else R.string.card_clockout_desc_off
        )
    }

    /**
     * S#7：保活行 contentDescription 随开关状态动态切换，与 updateClockOutRowDescription 同构。
     */
    private fun updateKeepaliveRowDescription(row: View, enabled: Boolean) {
        row.contentDescription = getString(
            if (enabled) R.string.card_keepalive_desc_on else R.string.card_keepalive_desc_off
        )
    }

    private fun showTimeConfigDialog() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_time_config, null)
        
        val cbMon = view.findViewById<android.widget.CheckBox>(R.id.cb_mon)
        val cbTue = view.findViewById<android.widget.CheckBox>(R.id.cb_tue)
        val cbWed = view.findViewById<android.widget.CheckBox>(R.id.cb_wed)
        val cbThu = view.findViewById<android.widget.CheckBox>(R.id.cb_thu)
        val cbFri = view.findViewById<android.widget.CheckBox>(R.id.cb_fri)
        val cbSat = view.findViewById<android.widget.CheckBox>(R.id.cb_sat)
        val cbSun = view.findViewById<android.widget.CheckBox>(R.id.cb_sun)
        
        cbMon.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_MON, LocalScheduleManager.getCycleDefault(0))
        cbTue.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_TUE, LocalScheduleManager.getCycleDefault(1))
        cbWed.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_WED, LocalScheduleManager.getCycleDefault(2))
        cbThu.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_THU, LocalScheduleManager.getCycleDefault(3))
        cbFri.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_FRI, LocalScheduleManager.getCycleDefault(4))
        cbSat.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_SAT, LocalScheduleManager.getCycleDefault(5))
        cbSun.isChecked = prefs.getBoolean(LocalScheduleManager.KEY_CYCLE_SUN, LocalScheduleManager.getCycleDefault(6))

        val tvMStart = view.findViewById<TextView>(R.id.tv_morning_start)
        val tvMEnd = view.findViewById<TextView>(R.id.tv_morning_end)
        val tvAStart = view.findViewById<TextView>(R.id.tv_afternoon_start)
        val tvAEnd = view.findViewById<TextView>(R.id.tv_afternoon_end)

        tvMStart.text = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_MORNING_START)
        tvMEnd.text = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_MORNING_END)
        tvAStart.text = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_START)
        tvAEnd.text = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_END)

        // 下班打卡开关（弹窗内）：初值取当前状态；标题行 row_clockout_toggle 作为点击代理
        val swClockOut = view.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.switch_clockout_dialog)
        swClockOut.isChecked = LocalScheduleManager.isClockOutEnabled(this)
        // Warning（二轮复核）：弹窗开关行的 contentDescription 必须随勾选态刷新，
        // 否则 TalkBack 始终误报 XML 静态默认的「已关闭」（isClockOutEnabled 默认 true 时视觉为开启）。
        val rowClockOut = view.findViewById<View>(R.id.row_clockout_toggle)
        updateClockOutRowDescription(rowClockOut, swClockOut.isChecked)
        rowClockOut.setOnClickListener {
            swClockOut.isChecked = !swClockOut.isChecked
            updateClockOutRowDescription(rowClockOut, swClockOut.isChecked)
        }

        val setupTimePicker = { tv: TextView ->
            tv.setOnClickListener {
                val (hour, minute) = try {
                    val parts = tv.text.toString().split(":")
                    parts[0].toInt() to parts[1].toInt()
                } catch (e: Exception) {
                    7 to 30 // 回退默认值
                }
                TimePickerDialog(this, { _, selectedHour, selectedMinute ->
                    tv.text = String.format(Locale.getDefault(), "%02d:%02d", selectedHour, selectedMinute)
                }, hour, minute, true).show()
            }
        }

        setupTimePicker(tvMStart)
        setupTimePicker(tvMEnd)
        setupTimePicker(tvAStart)
        setupTimePicker(tvAEnd)

        val titleView = TextView(this).apply {
            text = getString(R.string.dialog_title_time_config)
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.text_dark))
            setPadding(50, 50, 50, 10)
        }

        MaterialAlertDialogBuilder(this)
            .setCustomTitle(titleView)
            .setView(view)
            .setPositiveButton(getString(R.string.dialog_btn_save_apply)) { _, _ ->
                val mStartStr = tvMStart.text.toString()
                val mEndStr = tvMEnd.text.toString()
                val aStartStr = tvAStart.text.toString()
                val aEndStr = tvAEnd.text.toString()

                // W7：下班开关落盘（及配套撤销闹钟）提到时段校验之前。
                // 存量跨午夜时段会让下方 isValidSameDayRange 早退，若开关落盘在其后将被静默丢弃（用户「关不掉」）。
                // Critical #1：撤销动作必须绑定真实 ON→OFF 跃迁。旧值快照 + ClockOutTransitionPolicy
                // 保证「原本 OFF + 仅改时段 + 保存」这种无变更路径不再触发 cancelClockOutAlarms，
                // 避免无跃迁 cancel 抹掉已预排的下一工作日 1002、无跃迁 schedule 重抽下一工作日 1001。
                val clockOutWasEnabled = LocalScheduleManager.isClockOutEnabled(this)
                val clockOutFinal = swClockOut.isChecked
                LocalScheduleManager.setClockOutEnabled(this, clockOutFinal)
                if (ClockOutTransitionPolicy.shouldCancelOnTransition(clockOutWasEnabled, clockOutFinal)) {
                    ClockScheduler.cancelClockOutAlarms(this)
                }

                // 时段校验失败时的统一收尾（收敛为一处 lambda，避免两个早退分支复制粘贴漂移）：
                // 刷新回显 → 仅 OFF→ON 跃迁时按工作日/休息日分流补排（与 bindClockOutSwitch 同一契约）→ 弹提示。
                // 补齐 W7 早退分支「只落盘不排班」的缺口：防止看板/副标题显示已开启、但当天没有任何 1002。
                val finalizeInvalidRange = { toastRes: Int ->
                    syncClockOutSwitch(); updateStatusAndPermissionsUI(); updateConfigPreviews()
                    // Critical #1 + Warning #2（二轮）：按目标状态 clockOutFinal 判定会让「工作日 + 开关原本
                    // ON + 时段非法保存」重走 armClockOutToday 重抽 1002，触发 COMPENSATE 误补打；改走跃迁
                    // 契约后仅 OFF→ON 才补排。RESTDAY 时补排下一工作日 1002，与主路径（下方 else 分支）保持一致。
                    if (ClockOutTransitionPolicy.shouldScheduleOnTransition(clockOutWasEnabled, clockOutFinal)) {
                        if (LocalScheduleManager.getTodayWorkdayStatus(this) == LocalScheduleManager.WorkdayStatus.WORKDAY) {
                            // W#1：弹窗内保存同样禁止即时补打
                            // S#9：捕获返回值（弹窗保存路径暂不用于 Toast，仅消除重复补排）
                            ClockScheduler.armClockOutToday(this, allowCompensate = false)
                            // Warning #3（四轮）+ S#5：重复补排已删除——armClockOutToday 内部已自愈
                        } else {
                            ClockScheduler.scheduleNextWorkdayClockInInAdvance(this)
                        }
                    }
                    Toast.makeText(this, getString(toastRes), Toast.LENGTH_LONG).show()
                }

                // 时间校验已提取为 TimeValidator 纯函数（可单元测试）：同日时段，不支持跨午夜
                if (!TimeValidator.isValidSameDayRange(mStartStr, mEndStr)) {
                    // 时段无效：开关已落盘生效，仍单独提示并刷新回显，避免用户误以为「关不掉」
                    finalizeInvalidRange(R.string.toast_save_failed_morning)
                    return@setPositiveButton
                }
                if (!TimeValidator.isValidSameDayRange(aStartStr, aEndStr)) {
                    finalizeInvalidRange(R.string.toast_save_failed_afternoon)
                    return@setPositiveButton
                }

                prefs.edit()
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_MON, cbMon.isChecked)
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_TUE, cbTue.isChecked)
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_WED, cbWed.isChecked)
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_THU, cbThu.isChecked)
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_FRI, cbFri.isChecked)
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_SAT, cbSat.isChecked)
                    .putBoolean(LocalScheduleManager.KEY_CYCLE_SUN, cbSun.isChecked)
                    .apply()
                LocalScheduleManager.putTimeConfig(this, LocalScheduleManager.KEY_MORNING_START, mStartStr)
                LocalScheduleManager.putTimeConfig(this, LocalScheduleManager.KEY_MORNING_END, mEndStr)
                LocalScheduleManager.putTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_START, aStartStr)
                LocalScheduleManager.putTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_END, aEndStr)

                // Warning 2（五轮）：弹窗有效保存路径传 allowCompensate=false，UI 手动保存一律不即时补打
                val status = LocalScheduleManager.getTodayWorkdayStatus(this)
                if (status == LocalScheduleManager.WorkdayStatus.WORKDAY) {
                    ClockScheduler.scheduleTodayClockActions(this, allowCompensate = false)
                    // S#5（四轮）+ Warning #3：重复补排已删除——scheduleTodayClockActions 内部的 armClockOutToday
                    // 已改用 scheduleNextWorkdayClockOutInAdvance 自愈（completed/permission/COMPENSATE降级/SKIP 兜底），
                    // 外部不再补调，避免同一次点击双抽双覆盖。
                    Toast.makeText(this, getString(R.string.toast_time_config_saved_scheduled), Toast.LENGTH_SHORT).show()
                } else {
                    // Warning #3：RESTDAY + OFF→ON 跃迁时补排下一工作日 1002，避免本次开启要等到
                    // 下一次 00:30 DailySetupReceiver（可能被 Doze 吞掉）才生效。
                    if (ClockOutTransitionPolicy.shouldScheduleOnTransition(clockOutWasEnabled, clockOutFinal)) {
                        ClockScheduler.scheduleNextWorkdayClockInInAdvance(this)
                    }
                    Toast.makeText(this, getString(R.string.toast_time_config_saved_rest), Toast.LENGTH_SHORT).show()
                }
                // 弹窗保存后立即刷新主看板与副标题预览（Dialog 关闭后 onResume 也会刷新；此处主动刷新是为消除 dismiss→onResume 间短暂陈旧）
                syncClockOutSwitch()
                updateStatusAndPermissionsUI()
                updateConfigPreviews()
            }
            .setNegativeButton(getString(R.string.dialog_btn_cancel), null)
            .show()
    }

    /**
     * 设置项当前值副标题预览（P1）：主界面直接展示当前生效的周期、时段与例外规则。
     */
    private fun updateConfigPreviews() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val mStart = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_MORNING_START)
        val mEnd = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_MORNING_END)
        val aStart = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_START)
        val aEnd = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_END)
        tvSubtitleConfigTime.text = if (LocalScheduleManager.isClockOutEnabled(this)) {
            getString(R.string.subtitle_config_time, weekSummary(prefs), mStart, mEnd, aStart, aEnd)
        } else {
            // 下班已停用：走专用 4 占位字符串（保留「周期：」前缀与「上班 … ~ …」措辞），不在 Kotlin 硬编码 " · "
            // clockOutSuffix 仅停用态需要，移入本分支避免启用态无谓计算
            val clockOutSuffix = getString(R.string.chip_clockout_disabled)
            getString(R.string.subtitle_config_time_clockout_off, weekSummary(prefs), mStart, mEnd, clockOutSuffix)
        }

        val exceptionCount = com.lark.autoclock.utils.LocalScheduleManager.getAllExceptions(this).size
        tvSubtitleExceptions.text =
            if (exceptionCount > 0) getString(R.string.subtitle_exceptions_fmt, exceptionCount)
            else getString(R.string.subtitle_exceptions_none)
    }

    /**
     * 将周期勾选状态归纳为易读文案：每天 / 工作日（周一至周五）/ 逐项列举 / 未选择。
     * 默认值与 showTimeConfigDialog 保持一致：周一至周五开启，周末关闭。
     */
    private fun weekSummary(prefs: android.content.SharedPreferences): String {
        // 键与默认值统一取自 LocalScheduleManager（cycleKeys / getCycleDefault），不再散落裸字面量
        val labels = listOf(
            getString(R.string.week_mon), getString(R.string.week_tue), getString(R.string.week_wed),
            getString(R.string.week_thu), getString(R.string.week_fri), getString(R.string.week_sat),
            getString(R.string.week_sun)
        )
        val selected = LocalScheduleManager.cycleKeys.mapIndexed { i, key ->
            if (prefs.getBoolean(key, LocalScheduleManager.getCycleDefault(i))) labels[i] else null
        }.filterNotNull()
        return when {
            selected.size == 7 -> getString(R.string.week_summary_everyday)
            selected == labels.take(5) -> getString(R.string.week_summary_workday)
            selected.isEmpty() -> getString(R.string.week_summary_none)
            else -> selected.joinToString("、")
        }
    }

    private fun updateStatusAndPermissionsUI() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // 1. 无障碍权限状态
        val isAccessibilityEnabled = isAccessibilityServiceEnabled(this)
        if (isAccessibilityEnabled) {
            tvAccessibilityStatus.text = getString(R.string.status_authorized)
            tvAccessibilityStatus.setTextColor(getColor(R.color.status_green))
        } else {
            tvAccessibilityStatus.text = getString(R.string.status_unauthorized)
            tvAccessibilityStatus.setTextColor(getColor(R.color.status_red))
        }

        // 2. 电池优化白名单状态
        val isBatteryOptimizationIgnored = isIgnoringBatteryOptimizations(this)
        if (isBatteryOptimizationIgnored) {
            tvBatteryStatus.text = getString(R.string.status_battery_closed)
            tvBatteryStatus.setTextColor(getColor(R.color.status_green))
        } else {
            tvBatteryStatus.text = getString(R.string.status_not_closed)
            tvBatteryStatus.setTextColor(getColor(R.color.status_red))
        }

        // 3. 悬浮窗权限状态
        val isOverlayEnabled = Settings.canDrawOverlays(this)
        if (isOverlayEnabled) {
            tvOverlayStatus.text = getString(R.string.status_authorized)
            tvOverlayStatus.setTextColor(getColor(R.color.status_green))
        } else {
            tvOverlayStatus.text = getString(R.string.status_unauthorized)
            tvOverlayStatus.setTextColor(getColor(R.color.status_red))
        }

        // 4. 精确闹钟权限状态
        val isAlarmEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
        if (isAlarmEnabled) {
            tvAlarmStatus.text = getString(R.string.status_ready)
            tvAlarmStatus.setTextColor(getColor(R.color.status_green))
        } else {
            tvAlarmStatus.text = getString(R.string.status_not_ready)
            tvAlarmStatus.setTextColor(getColor(R.color.status_red))
        }

        // 5. 开机自启动权限配置状态（基于用户操作闭环标记）
        val isAutostartConfigured = prefs.getBoolean(KEY_AUTOSTART_CONFIGURED, false)
        if (isAutostartConfigured) {
            tvAutostartStatus.text = getString(R.string.status_autostart_configured)
            tvAutostartStatus.setTextColor(getColor(R.color.status_green))
        } else {
            tvAutostartStatus.text = getString(R.string.status_go_config)
            tvAutostartStatus.setTextColor(getColor(R.color.primary_blue))
        }

        // 6. 全局状态卡片与主按钮更新
        val isServiceRunning = isAccessibilityEnabled // 无障碍开启即代表服务在后台激活

        if (isServiceRunning) {
            // 服务已在运行时，主按钮语义切换为“重新同步 / 刷新今日守护”，避免与上方看板“今日打卡已安排”产生认知冲突
            btnScheduleTasks.setText(R.string.btn_refresh_guard)
            btnScheduleTasks.setIconResource(R.drawable.ic_autorenew)
            btnScheduleTasks.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.primary_blue))

            val status = com.lark.autoclock.utils.LocalScheduleManager.getTodayWorkdayStatus(this)
            if (status == com.lark.autoclock.utils.LocalScheduleManager.WorkdayStatus.WORKDAY) {
                // 与 Constants 中共享的默认时段一致
                val mStart = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_MORNING_START)
                val mEnd = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_MORNING_END)
                val aStart = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_START)
                val aEnd = LocalScheduleManager.getTimeConfig(this, LocalScheduleManager.KEY_AFTERNOON_END)
                tvGlobalStatus.text = getString(R.string.status_global_scheduled)
                tvGlobalStatus.setTextColor(getColor(R.color.success_green))
                tvGlobalStatusDesc.text = getString(R.string.status_desc_global_scheduled)
                cardGlobalStatus.setCardBackgroundColor(android.content.res.ColorStateList.valueOf(getColor(R.color.success_green_bg)))

                // 时段胶囊：结构化展示上/下午随机窗口及今日打卡进度（双行状态指示）
                val isMorningDone = ClockScheduler.isClockAlreadyCompletedToday(this, Constants.CLOCK_TYPE_CLOCK_IN)
                val isAfternoonDone = ClockScheduler.isClockAlreadyCompletedToday(this, Constants.CLOCK_TYPE_CLOCK_OUT)

                chipMorning.text = formatChipText(
                    getString(R.string.chip_morning_window, mStart, mEnd),
                    mEnd,
                    isMorningDone
                )
                // Warning #5：chipAfternoon 三态优先级 —— 已完成 > 已停用 > 待触发。
                // 今日已成功打卡时，即便用户之后关闭开关也必须保留「今日已完成 ✅」，
                // 避免与 ScheduleLogger 历史日志相互矛盾、误导用户是否补打。
                val isClockOutEnabledNow = LocalScheduleManager.isClockOutEnabled(this)
                chipAfternoon.text = when {
                    isAfternoonDone -> formatChipText(
                        getString(R.string.chip_afternoon_window, aStart, aEnd),
                        aEnd,
                        true
                    )
                    !isClockOutEnabledNow -> formatDisabledChip(
                        getString(R.string.chip_clockout_disabled),
                        getString(R.string.chip_clockout_disabled_sub)
                    )
                    else -> formatChipText(
                        getString(R.string.chip_afternoon_window, aStart, aEnd),
                        aEnd,
                        false
                    )
                }
                layoutStatusChips.visibility = View.VISIBLE
            } else {
                tvGlobalStatus.text = getString(R.string.status_global_rest)
                tvGlobalStatus.setTextColor(getColor(R.color.primary_blue))
                tvGlobalStatusDesc.text = getString(R.string.status_desc_global_rest)
                cardGlobalStatus.setCardBackgroundColor(android.content.res.ColorStateList.valueOf(getColor(R.color.light_blue_bg)))
                layoutStatusChips.visibility = View.GONE
            }
        } else {
            // 服务未运行时，保持大绿色的“立即启用”主行动点
            btnScheduleTasks.setText(R.string.btn_start_guard)
            btnScheduleTasks.setIconResource(R.drawable.ic_play_arrow)
            btnScheduleTasks.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.status_green))

            tvGlobalStatus.text = getString(R.string.status_global_not_running)
            tvGlobalStatus.setTextColor(getColor(R.color.error_red_dark))
            tvGlobalStatusDesc.text = getString(R.string.status_desc_global_not_running)
            cardGlobalStatus.setCardBackgroundColor(android.content.res.ColorStateList.valueOf(getColor(R.color.error_bg)))
            layoutStatusChips.visibility = View.GONE
        }
    }

    /**
     * 格式化时段胶囊内容（双行展示：第 1 行时段窗口，第 2 行打卡完成状态）
     * 状态分为三态：
     * 1. 已打卡完成 -> 今日已完成 ✅ (状态绿)
     * 2. 未完成且已逾期 -> 已过窗口未打卡 ⚠️ (状态红，强提示用户去手动补卡)
     * 3. 未完成且未到期 -> 等待自动触发 ⏳ (品牌蓝)
     */
    private fun formatChipText(windowText: String, endTime: String, isDone: Boolean): SpannableString {
        val (statusText, color) = when {
            isDone -> getString(R.string.status_clock_done) to getColor(R.color.status_green)
            TimeValidator.isTimePassed(endTime) -> getString(R.string.status_clock_missed) to getColor(R.color.status_red)
            else -> getString(R.string.status_clock_pending) to getColor(R.color.primary_blue)
        }
        val fullText = "$windowText\n$statusText"
        val spannable = SpannableString(fullText)

        // 第 1 行：时段窗口描述（使用次级文字颜色）
        spannable.setSpan(
            ForegroundColorSpan(getColor(R.color.text_secondary)),
            0,
            windowText.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )

        // 第 2 行：打卡完成状态（粗体，状态色彩分明）
        val startIndex = windowText.length + 1
        val endIndex = fullText.length
        spannable.setSpan(
            ForegroundColorSpan(color),
            startIndex,
            endIndex,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        spannable.setSpan(
            StyleSpan(Typeface.BOLD),
            startIndex,
            endIndex,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return spannable
    }

    /**
     * 停用态胶囊（下班开关关闭）：与 formatChipText 一致输出两行、保持两胶囊等高，
     * 但两行均为次级文字色，不参与「已完成/已过点」状态着色，避免误导。
     */
    private fun formatDisabledChip(mainText: String, subText: String): SpannableString {
        val fullText = "$mainText\n$subText"
        val spannable = SpannableString(fullText)
        val secondary = getColor(R.color.text_secondary)
        spannable.setSpan(ForegroundColorSpan(secondary), 0, mainText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        spannable.setSpan(ForegroundColorSpan(secondary), mainText.length + 1, fullText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return spannable
    }

    private fun isAccessibilityServiceEnabled(context: Context): Boolean =
        com.lark.autoclock.utils.AccessibilityAutoEnableUtil.isServiceEnabledInSettings(context)

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }
        return true
    }
}
