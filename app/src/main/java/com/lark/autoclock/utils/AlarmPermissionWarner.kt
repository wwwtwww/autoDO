package com.lark.autoclock.utils

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.lark.autoclock.Constants
import com.lark.autoclock.R

/**
 * 精确闹钟权限巡检与显式告警。
 *
 * 历史教训：Android 14（targetSdk 34）上 SCHEDULE_EXACT_ALARM 可被系统/用户撤销，
 * 旧代码在 canScheduleExactAlarms() == false 时仅 Log.e 静默 return，
 * 导致整条闹钟调度链永久断裂而用户毫无感知。
 * 现统一改为：高优先级通知（点击直达授权页）+ 调度日志双通道告警。
 *
 * 刷屏保护：ClockActionReceiver 为了让漏网闹钟也能重武装调度链，把 scheduleDailySetup 排在门控 return
 * 之前，因此权限缺失期间每次闹钟触发都会重跑一次探测。故本类对告警做小时级去重（见
 * WARN_THROTTLE_INTERVAL_MS）：窗口内的重复发现只记 Log.w，不再推通知 / 写调度日志。
 * 去重仅作用于「告警呈现」，返回值语义不变（权限缺失恒返回 true），绝不改变调度 / 续链行为。
 * 窗口重置：探测到权限已恢复时立即重置去重窗口（见 warnIfExactAlarmDenied 首行），
 * 保证「缺失→告警→重新授权→再次被回收」的第二次回收不被旧窗口静默。
 */
object AlarmPermissionWarner {

    /** 权限告警去重窗口：同一小时内多次发现权限缺失只完整告警一次（通知 + 调度日志） */
    private const val WARN_THROTTLE_INTERVAL_MS = 3_600_000L

    /**
     * 哨兵值：从未告警过。不能用 0 做初值——elapsedRealtime 从开机起算，
     * 否则开机 1 小时内的第一次权限缺失会被误判为「窗口内重复」而静默。
     */
    private const val NEVER_WARNED = Long.MIN_VALUE

    private val throttleLock = Any()

    /** 上一次完整告警的进程级单调时间戳（SystemClock.elapsedRealtime，不受用户改表 / 校时影响） */
    private var lastWarnElapsedRealtime = NEVER_WARNED

    /**
     * 取得本次告警配额：距上次完整告警超过去重窗口（或从未告警）时返回 true 并刷新时间戳；
     * 窗口内返回 false，由调用方降级为 Log.w。Receiver / Worker / UI 可能并发调用，
     * 故用锁保证同一时刻只有一方能拿到配额。
     */
    private fun tryAcquireWarningSlot(nowElapsedRealtime: Long): Boolean = synchronized(throttleLock) {
        val last = lastWarnElapsedRealtime
        if (last != NEVER_WARNED && nowElapsedRealtime - last < WARN_THROTTLE_INTERVAL_MS) {
            false
        } else {
            lastWarnElapsedRealtime = nowElapsedRealtime
            true
        }
    }

    fun hasExactAlarmPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return alarmManager.canScheduleExactAlarms()
    }

    /**
     * 若精确闹钟权限缺失，发送高优先级告警通知并写调度日志（同一小时内重复发现只降级为 Log.w）。
     * 权限存在时顺带重置去重窗口：否则「缺失→告警→重新授权→1 小时内再次被回收」的第二轮
     * 缺失只会被静默成 Log.w，用户完全无感但闹钟链停摆（本类注释记录过的静默断链历史教训）。
     *
     * @param callerTag 调用方标识，用于日志定位是哪个调度环节发现权限缺失
     * @return true = 权限缺失（调用方应中止闹钟下发）；去重不影响该返回值
     */
    fun warnIfExactAlarmDenied(context: Context, callerTag: String): Boolean {
        if (hasExactAlarmPermission(context)) {
            // Warning #4：权限恢复即重置窗口，下次被回收时无论距上次告警多久都能完整提醒
            synchronized(throttleLock) { lastWarnElapsedRealtime = NEVER_WARNED }
            // S#9：权限已恢复，撤销旧的告警通知，避免状态栏残留过期信息
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.cancel(Constants.ALARM_PERMISSION_NOTIFICATION_ID)
            return false
        }

        // 无论是否处于去重窗口，调用方都必须中止下发（返回 true），续链 / 重武装行为完全不变
        if (!tryAcquireWarningSlot(SystemClock.elapsedRealtime())) {
            Log.w("AutoClock", "[$callerTag] 精确闹钟权限缺失（1 小时内已告警，本次不重复推送通知）")
            return true
        }

        Log.e("AutoClock", "[$callerTag] 精确闹钟权限缺失，闹钟下发中止，已发送告警通知")
        ScheduleLogger.log(context, "❌精确闹钟权限缺失（$callerTag），闹钟下发中止，已发送告警通知")

        NotificationUtil.createAllChannels(context)

        // 直达精确闹钟授权页；极端 ROM 无此页面接收方时降级到应用详情页。
        // 注意：Intent 构造与 PendingIntent.getActivity 均不抛异常，ActivityNotFoundException
        // 发生在用户点击通知后系统端 startActivity 时（进程外、不可捕获），
        // 因此必须用 resolveActivity 前置探活，而非 try-catch。
        val exactAlarmIntent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        val settingsIntent = if (exactAlarmIntent.resolveActivity(context.packageManager) != null) {
            exactAlarmIntent
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(context, Constants.CHANNEL_ID_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(context.getString(R.string.notif_alarm_perm_title))
            .setContentText(context.getString(R.string.notif_alarm_perm_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        notificationManager.notify(Constants.ALARM_PERMISSION_NOTIFICATION_ID, notification)
        return true
    }
}
