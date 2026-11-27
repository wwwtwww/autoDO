package com.lark.autoclock.scheduler

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.lark.autoclock.Constants
import com.lark.autoclock.R
import com.lark.autoclock.WakeActivity
import com.lark.autoclock.utils.LocalScheduleManager
import com.lark.autoclock.utils.NotificationUtil
import com.lark.autoclock.utils.ScheduleLogger

class ClockActionReceiver : BroadcastReceiver() {
    companion object {
        const val WAKE_NOTIFICATION_ID = 10001
        var staticWakeLock: PowerManager.WakeLock? = null

        @Synchronized
        fun releaseWakeLock() {
            if (staticWakeLock?.isHeld == true) {
                try { staticWakeLock?.release() } catch (e: Exception) {}
            }
            staticWakeLock = null
        }

        /**
         * 原子性地释放旧 WakeLock 并赋值新 WakeLock，防止并发场景下泄漏。
         * JVM 监视器可重入，内部调用 releaseWakeLock() 不会死锁。
         */
        @Synchronized
        fun swapWakeLock(newLock: PowerManager.WakeLock) {
            releaseWakeLock()
            staticWakeLock = newLock
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val clockType = intent.getStringExtra(Constants.EXTRA_CLOCK_TYPE) ?: Constants.CLOCK_TYPE_UNKNOWN
    
        // ======== S#6：WakeLock 持锁区间提前到 scheduleDailySetup 之前，确保整条链（调度链自愈 + 门控 + 通知/启动）均在锁保护下执行 ========
        // FULL_WAKE_LOCK 已废弃，但 BroadcastReceiver 无 Window，无法使用 WindowManager Flags。
        // 此锁用于在闹钟触发到 WakeActivity 启动的间隙保持 CPU + 屏幕唤醒，WakeActivity 启动后
        // 依靠其自身的 FLAG_TURN_SCREEN_ON / setShowWhenLocked 等机制接管亮屏。
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wakeLock = powerManager.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or
            PowerManager.ACQUIRE_CAUSES_WAKEUP or
            PowerManager.ON_AFTER_RELEASE,
            "autoDO::FullWakeLock"
        )
        wakeLock.acquire(Constants.WAKELOCK_ACQUIRE_DURATION) // 持有配置的兜底时长
        swapWakeLock(wakeLock) // 原子性释放旧锁并赋新锁，防止并发泄漏
        Log.d("AutoClock", "WakeLock 已获取，屏幕应该已被点亮")
    
        // 调度链自愈（须早于下班门控）：任何打卡闹钟被触发都顺手重武装凌晨主备调度链（幂等，可安全重复调用）。
        // 必须放在门控 return 之前——一条本该被 cancelClockOutAlarms 撤销却仍触发的闹钟，正是「撤销未生效/调度链异常」
        // 的强信号，此刻最需要重武装；且若当天 1001 走完成态跳过/SKIP 不发 broadcast，这条漏网下班闹钟可能是当天唯一的续链机会。
        // 权限缺失期间，本次重武装会重跑一次 canScheduleExactAlarms 探测：告警呈现已由 AlarmPermissionWarner
        // 做小时级去重（窗口内只降级为 Log.w），因此这里无需为防告警刷屏而提前 return，续链行为保持不变。
        ClockScheduler.scheduleDailySetup(context)
    
        // 触发侧兜底门控：即使旧的 1002 / 下班重试闹钟漏网被触发，只要下班开关已关闭，
        // 也不再走 WakeActivity / 无障碍链，仅记一条调度日志后直接返回（与排班侧门控形成双保险）。
        if (clockType == Constants.CLOCK_TYPE_CLOCK_OUT && !LocalScheduleManager.isClockOutEnabled(context)) {
            Log.d("AutoClock", "下班打卡已停用，忽略本次触发（类型: $clockType）")
            ScheduleLogger.log(context, "下班打卡已停用，忽略本次触发")
            // W#2（四轮）：门控 return 前释放 WakeLock，否则本次无事可做、WakeActivity 不会启动去释放
            releaseWakeLock()
            return
        }
        val delayedRetryCount = intent.getIntExtra(Constants.EXTRA_DELAYED_RETRY_COUNT, 0)
        val unconfirmedRetryCount = intent.getIntExtra(Constants.EXTRA_UNCONFIRMED_RETRY_COUNT, 0)
        val alarmSource = intent.getStringExtra(Constants.EXTRA_ALARM_SOURCE) ?: Constants.ALARM_SOURCE_UNKNOWN
        Log.d("AutoClock", "=== ClockActionReceiver.onReceive 已执行！类型: $clockType, 来源: $alarmSource, 延迟重试计数: $delayedRetryCount, 未确认重试计数: $unconfirmedRetryCount ===")
        ScheduleLogger.log(context, "打卡闹钟触发: $clockType（来源: $alarmSource）")

        // ======== 第 2 层：发送全屏通知（用于穿透锁屏启动 WakeActivity）========
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = Constants.CHANNEL_ID_WAKE

        NotificationUtil.createAllChannels(context)

        val wakeIntent = Intent(context, WakeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(Constants.EXTRA_CHAIN_ACTION, Constants.ACTION_START_CLOCK_IN)
            putExtra(Constants.EXTRA_CLOCK_TYPE, clockType)
            putExtra(Constants.EXTRA_DELAYED_RETRY_COUNT, delayedRetryCount)
            putExtra(Constants.EXTRA_UNCONFIRMED_RETRY_COUNT, unconfirmedRetryCount)
        }

        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(context, 0, wakeIntent, pendingFlags)

        val notificationBuilder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(context.getString(R.string.notif_wake_title))
            .setContentText(context.getString(R.string.notif_wake_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setAutoCancel(true)

        notificationManager.notify(WAKE_NOTIFICATION_ID, notificationBuilder.build())
        Log.d("AutoClock", "全屏通知已发送，ID: $WAKE_NOTIFICATION_ID")

        // ======== 第 3 层：best-effort 直接启动（Android 10+ / 部分 ROM 可能拦截，不能作为成功依据）========
        try {
            // 复用上方 wakeIntent：内容与 Flags 和全屏通知完全一致，无需重复构造
            context.startActivity(wakeIntent)
            Log.d("AutoClock", "已尝试直接启动 WakeActivity（best-effort，实际可能被系统拦截）")
        } catch (e: Exception) {
            Log.e("AutoClock", "直接启动 WakeActivity 被拦截或失败，仅依赖全屏通知路径: ${e.message}")
        }
    }
}
