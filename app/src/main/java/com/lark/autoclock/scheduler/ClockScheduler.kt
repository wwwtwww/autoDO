package com.lark.autoclock.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.random.Random
import com.lark.autoclock.Constants
import com.lark.autoclock.utils.AlarmPermissionWarner
import com.lark.autoclock.utils.LocalScheduleManager
import com.lark.autoclock.utils.ScheduleLogger

object ClockScheduler {
    
    // 共享 SharedPreferences 常量，供 BootReceiver / MainActivity 等组件统一引用
    const val PREFS_NAME = "AutoClockPrefs"
    const val KEY_KEEPALIVE_ENABLED = "keepalive_enabled"
    // 打卡完成状态位（按日期隔离，次日自动失效），用于防重复打卡
    const val KEY_COMPLETED_CLOCK_IN_DATE = "completed_clock_in_date"
    const val KEY_COMPLETED_CLOCK_OUT_DATE = "completed_clock_out_date"

    // ===== requestCode 基址已集中至 Constants.RequestCode（S#8）=====
    // 本文件内统一通过 Constants.RequestCode.* 引用，禁止再出现裸字面量。
    // 码段地图见 Constants.kt RequestCode 对象注释。

    /**
     * 打卡闹钟的决策结果
     */
    enum class ClockAction {
        /** 正常下发精准闹钟 */
        SCHEDULE,
        /** 时序滞后，需立即补打卡 */
        COMPENSATE,
        /** 已超过补偿截止时间，跳过 */
        SKIP
    }

    /**
     * S#7：armClockOutToday 入口短路决策枚举（纯函数输出，可单测真值表钉死）。
     * 优先级：DISABLED > COMPLETED_TODAY > RESTDAY > PERMISSION_MISSING > scheduledAction 透传。
     */
    enum class ArmDecision {
        /** 正常下发精准闹钟 */
        SCHEDULE,
        /** 时序滞后，需立即补打卡（仅 allowCompensate=true 时执行） */
        COMPENSATE,
        /** 已过截止线：不做任何操作（但 armClockOutToday 内部会兜底补排下一工作日） */
        SKIP,
        /** 今日已完成 / 休息日 / 权限缺失：推迟到下一工作日保底 */
        NEXT_WORKDAY,
        /** S#5（五轮）：下班开关已关闭，短路退出（与 SKIP 区分，供 Toast 枚举映射） */
        DISABLED
    }

    /**
     * Critical 1（五轮）：Toast 文案枚举，解耦 R.string 依赖，纯函数可单测钉死真值表。
     */
    enum class ClockOutToastKey {
        /** 下班打卡已关闭 */
        OFF,
        /** 休息日开启 → 下一工作日生效 */
        ON_REST,
        /** 工作日开启 → 今日已重新排班 */
        ON_WORKDAY_SCHEDULE,
        /** 工作日开启但时段已过 / 已完成 / 权限缺失 → 下一工作日生效 */
        ON_WORKDAY_PASSED
    }

    /**
     * Critical 1（五轮）：纯函数，按「开关方向 + 工作日/休息日 + decision」三维度选 Toast 文案。
     * 优先级：!newState→OFF；非工作日→ON_REST；decision==SCHEDULE→ON_WORKDAY_SCHEDULE；其余→ON_WORKDAY_PASSED。
     */
    internal fun resolveClockOutToastKey(
        newState: Boolean,
        isWorkday: Boolean,
        decision: ArmDecision?
    ): ClockOutToastKey {
        if (!newState) return ClockOutToastKey.OFF
        if (!isWorkday) return ClockOutToastKey.ON_REST
        return if (decision == ArmDecision.SCHEDULE) ClockOutToastKey.ON_WORKDAY_SCHEDULE
        else ClockOutToastKey.ON_WORKDAY_PASSED
    }

    /**
     * 纯函数：判定上班打卡应执行的动作。
     * @param scheduledTimeMillis 随机计算出的上班打卡闹钟时间
     * @param currentTimeMillis  当前真实系统时间
     * @return SCHEDULE=正常下发, COMPENSATE=立即补卡, SKIP=跳过
     *
     * 补偿截止线：当天 11:30。超过此时间认为补打上班卡已无意义。
     */
    fun resolveClockInAction(scheduledTimeMillis: Long, currentTimeMillis: Long): ClockAction {
        if (scheduledTimeMillis > currentTimeMillis) return ClockAction.SCHEDULE
        val limitCal = Calendar.getInstance().apply {
            timeInMillis = currentTimeMillis
            set(Calendar.HOUR_OF_DAY, 11)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return if (currentTimeMillis < limitCal.timeInMillis) ClockAction.COMPENSATE else ClockAction.SKIP
    }

    /**
     * 纯函数：判定下班打卡应执行的动作。
     * @param scheduledTimeMillis 随机计算出的下班打卡闹钟时间
     * @param currentTimeMillis  当前真实系统时间
     * @return SCHEDULE=正常下发, COMPENSATE=立即补卡, SKIP=跳过
     *
     * 补偿截止线：当天 22:00。超过此时间认为补打下班卡已无意义。
     */
    fun resolveClockOutAction(scheduledTimeMillis: Long, currentTimeMillis: Long): ClockAction {
        if (scheduledTimeMillis > currentTimeMillis) return ClockAction.SCHEDULE
        val limitCal = Calendar.getInstance().apply {
            timeInMillis = currentTimeMillis
            set(Calendar.HOUR_OF_DAY, 22)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return if (currentTimeMillis < limitCal.timeInMillis) ClockAction.COMPENSATE else ClockAction.SKIP
    }

    /**
     * 纯函数：「是否下发 1002」的最终判定（无 Robolectric 环境下将门控决策下沉一层，可单测）。
     * 关闭开关或今天已完成 → SKIP；否则沿用基于随机时刻算出的 scheduledAction（SCHEDULE/COMPENSATE/SKIP）。
     */
    fun resolveClockOutAlarmPolicy(
        clockOutEnabled: Boolean,
        isCompletedToday: Boolean,
        scheduledAction: ClockAction
    ): ClockAction {
        if (!clockOutEnabled) return ClockAction.SKIP
        if (isCompletedToday) return ClockAction.SKIP
        return scheduledAction
    }

    /**
     * 记录某班次今天已确认打卡成功（防重复打卡状态位，按 yyyy-MM-dd 日期隔离，次日自动失效）。
     * 仅在无障碍服务检测到明确成功文字后调用；「⚠️未确认」不打标记，以免阻断未确认重试。
     */
    fun markClockCompleted(context: Context, clockType: String) {
        val key = when (clockType) {
            Constants.CLOCK_TYPE_CLOCK_IN -> KEY_COMPLETED_CLOCK_IN_DATE
            Constants.CLOCK_TYPE_CLOCK_OUT -> KEY_COMPLETED_CLOCK_OUT_DATE
            else -> return // 测试卡等非正式类型不记录
        }
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(key, dateStr).apply()
    }

    /**
     * 判断某班次今天是否已确认打卡成功。
     * 用于拦截重复排班/补偿：WorkManager 健康检查、开机广播等白天乱序入口调用
     * scheduleTodayClockActions 时，已完成班次不再走 COMPENSATE 补打，防止二次打卡。
     */
    fun isClockAlreadyCompletedToday(context: Context, clockType: String): Boolean {
        val key = when (clockType) {
            Constants.CLOCK_TYPE_CLOCK_IN -> KEY_COMPLETED_CLOCK_IN_DATE
            Constants.CLOCK_TYPE_CLOCK_OUT -> KEY_COMPLETED_CLOCK_OUT_DATE
            else -> return false
        }
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, "") == dateStr
    }

    /**
     * 激活每天凌晨的日程调度器（主链 00:30 + 备链 00:45 双链互备）。
     *
     * 历史教训：单链 00:30 闹钟一旦被 Doze/OEM 省电策略吞掉，整条调度链静默断裂
     * （曾导致周末断链后周一漏卡）。备链与主链严格配对（主链时刻 +15 分钟），
     * 仅当主链未触发时才接管；主链成功执行后会取消当次备链（见 cancelBackupDailySetup），
     * 避免健康夜晚备链二次唤醒、重复随机排班。
     */
    fun scheduleDailySetup(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (AlarmPermissionWarner.warnIfExactAlarmDenied(context, "scheduleDailySetup")) return

        val mainAt = nextDailySetupTime()
        // 备链与主链配对：永远是「下一次主链 +15 分钟」，而非「今天 00:45」
        val backupAt = computeBackupSetupTime(mainAt)

        setDailySetupAlarm(context, alarmManager, Constants.RequestCode.DAILY_SETUP_MAIN, mainAt, Constants.ALARM_SOURCE_DAILY_SETUP_MAIN)
        setDailySetupAlarm(context, alarmManager, Constants.RequestCode.DAILY_SETUP_BACKUP, backupAt, Constants.ALARM_SOURCE_DAILY_SETUP_BACKUP)
        ScheduleLogger.log(context, "凌晨调度链已武装: 主链 ${formatTime(mainAt)} / 备链 ${formatTime(backupAt)}")
    }

    /**
     * 取消待触发的凌晨备链闹钟（requestCode 5000）。
     * 主链准时执行成功后、且必须在重新武装之前调用（先取消、后武装），
     * 防止昨天武装的今天备链在 15 分钟后二次唤醒并重复随机排班。
     * 注意：PendingIntent 匹配只看 component+requestCode，不带 extras 也能命中已武装的备链。
     */
    fun cancelBackupDailySetup(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, DailySetupReceiver::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context, Constants.RequestCode.DAILY_SETUP_BACKUP, intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        pendingIntent?.let {
            alarmManager.cancel(it)
            Log.d("AutoClock", "主链已成功执行，已取消今天的备链闹钟（防二次唤醒）")
        }
    }

    /**
     * 下班撤销集合的单一事实来源（Suggestion #7）：单元测试直接钉死本函数返回值，
     * 避免测试侧「重建」集合——若 1-based/0-based 段写反（漏 3001 / 多出 3000），重建式测试仍会全绿。
     * internal 仅为供单测；生产代码请走 cancelClockOutAlarms 入口。
     */
    internal fun clockOutCancelRequestCodes(): List<Int> =
        listOf(Constants.RequestCode.CLOCK_OUT_MAIN) +
            (0 until Constants.DELAYED_RETRY_COUNT).map { Constants.RequestCode.DELAYED_RETRY_CLOCK_OUT_BASE + it } +
            (1..Constants.MAX_UNCONFIRMED_RETRY_COUNT).map { Constants.RequestCode.UNCONFIRMED_RETRY_CLOCK_OUT_BASE + it }

    /**
     * 撤销全部与下班相关的待触发闹钟（关闭开关时调用，与 cancelBackupDailySetup 同构：
     * FLAG_NO_CREATE 探活，未命中即 no-op，不抛异常）。
     * - 1002：当日下班 + 预排的下一工作日下班共用同一 requestCode（scheduleNextWorkdayAlarms 亦传 1002），cancel 一次同时覆盖两者。
     * - {2000..2000+DELAYED_RETRY_COUNT-1}：下班延迟全量重试（requestCode = 下班基址 2000 + currentRetryCount，0-based）。
     * - {3001..3000+MAX_UNCONFIRMED_RETRY_COUNT}：下班未确认自动重试（requestCode = 下班基址 3000 + nextRetryCount，1-based）。
     * 撤销集合实测为 {1002, 2000, 2001, 3001}（DELAYED_RETRY_COUNT=2、MAX_UNCONFIRMED_RETRY_COUNT=1）。
     * 本集合与上班段 2100+/3100+ 无交集，已由 SchedulerRobustnessTest 钉死。
     * 触发侧门控（ClockActionReceiver）仍作为最终兜底保留。
     */
    fun cancelClockOutAlarms(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val codes = clockOutCancelRequestCodes()
        codes.forEach { code ->
            val pendingIntent = PendingIntent.getBroadcast(
                context, code, Intent(context, ClockActionReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            pendingIntent?.let { alarmManager.cancel(it) }
        }
        Log.d("AutoClock", "已撤销下班相关闹钟: $codes")
    }

    /** 计算下一个凌晨 00:30 调度时刻（基于当前系统时间） */
    private fun nextDailySetupTime(): Long = computeNextDailySetupTime(System.currentTimeMillis())

    /**
     * 纯函数：计算给定时刻之后的下一个凌晨 00:30 时间戳。
     * 边界语义：恰好等于 00:30:00.000 也顺延到明天（闹钟已到期，重排毫无意义）。
     */
    fun computeNextDailySetupTime(now: Long): Long {
        val calendar = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (calendar.timeInMillis <= now) {
            calendar.add(Calendar.DAY_OF_YEAR, 1)
        }
        return calendar.timeInMillis
    }

    /** 纯函数：备链时刻 = 主链时刻 + 固定偏移（保证主备严格配对到同一天） */
    fun computeBackupSetupTime(mainAt: Long): Long =
        mainAt + Constants.BACKUP_DAILY_SETUP_OFFSET_MINUTES * 60_000L

    private fun setDailySetupAlarm(context: Context, alarmManager: AlarmManager, requestCode: Int, triggerAt: Long, source: String) {
        val intent = Intent(context, DailySetupReceiver::class.java).apply {
            putExtra(Constants.EXTRA_ALARM_SOURCE, source)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        dispatchAlarmClock(context, alarmManager, requestCode, triggerAt, pendingIntent)
    }

    /**
     * 统一下发最高优先级闹钟（所有闹钟下发的唯一出口）。
     * minSdk = 26，setAlarmClock（API 21+）恒可用，无需任何版本降级分支。
     * setAlarmClock 属于系统级 AlarmClock 视图，具备最高级别的硬件闹钟唤醒优先级，
     * 在 realme UI / ColorOS / MIUI 深度 Doze 休眠模式下能够强行穿透并唤醒设备。
     */
    private fun dispatchAlarmClock(context: Context, alarmManager: AlarmManager, requestCode: Int, triggerAt: Long, pendingIntent: PendingIntent) {
        val showIntent = Intent(context, com.lark.autoclock.MainActivity::class.java)
        val showPendingIntent = PendingIntent.getActivity(
            context, requestCode, showIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showPendingIntent), pendingIntent)
    }

    private fun formatTime(timeInMillis: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(timeInMillis))

    /**
     * 读取并解析时段配置为 [startHour, startMinute, endHour, endMinute]（异常收窄的统一出口）。
     *
     * 只吞掉「存量数据格式损坏」这类可恢复异常：NumberFormatException（时段值不是合法数字）与
     * IndexOutOfBoundsException（缺少 ":" 分隔符），记录与实际原因一致的日志后回退默认时段；
     * LocalScheduleManager.getTimeConfig 抛出的 IllegalArgumentException（未知 / 空白配置 key）属调用方
     * 编程错误，不捕获、让它自然抛出，避免把缺陷静默降级成看似正常的默认时段。
     * 注：NumberFormatException 是 IllegalArgumentException 的子类，catch 子类不会拦截父类异常，方向正确。
     */
    private fun parseTimeConfigRange(
        context: Context,
        startKey: String,
        endKey: String,
        defaultStart: String,
        defaultEnd: String,
        rangeTag: String
    ): List<Int> {
        fun parsePair(value: String): List<Int> {
            val parts = value.split(":")
            return listOf(parts[0].toInt(), parts[1].toInt())
        }

        return try {
            parsePair(LocalScheduleManager.getTimeConfig(context, startKey)) +
                parsePair(LocalScheduleManager.getTimeConfig(context, endKey))
        } catch (ex: NumberFormatException) {
            Log.e("AutoClock", "${rangeTag}时段配置不是合法数字，回退默认 $defaultStart~$defaultEnd: ${ex.message}")
            parsePair(defaultStart) + parsePair(defaultEnd)
        } catch (ex: IndexOutOfBoundsException) {
            Log.e("AutoClock", "${rangeTag}时段配置缺少 \":\" 分隔符，回退默认 $defaultStart~$defaultEnd: ${ex.message}")
            parsePair(defaultStart) + parsePair(defaultEnd)
        }
    }

    /**
     * 当今天为休息日/周末时，预先计算并下发最近未来工作日的上班（以及受下班开关门控的下班）保底闹钟。
     * 防止手机在周末长时间（54+小时）熄屏休眠导致系统冻结进程或错过凌晨调度。
     * 下班部分受独立开关控制：关闭时 includeClockOut=false，退化为只排下一工作日上班保底。
     */
    fun scheduleNextWorkdayClockInInAdvance(context: Context) {
        // includeClockOut 受下班独立开关控制；关闭时退化为只排下一工作日上班保底
        scheduleNextWorkdayAlarms(context, includeClockIn = true, includeClockOut = LocalScheduleManager.isClockOutEnabled(context))
    }

    /**
     * Warning #3（四轮）+ S#6（五轮）：下班专用补排——只补下一工作日 1002，绝不触碰 1001。
     * armClockOutToday 内部 completed/permission/COMPENSATE降级/SKIP 兜底统一调用此函数，
     * 杜绝此前误调 scheduleNextWorkdayClockInInAdvance（includeClockIn=true）重抽上班 1001 的回归。
     * S#6：补开关门控——若下班开关已关闭则跳过，避免形成绕过门控的第三条通道。
     */
    fun scheduleNextWorkdayClockOutInAdvance(context: Context) {
        if (!LocalScheduleManager.isClockOutEnabled(context)) {
            Log.d("AutoClock", "下班专用补排：开关已关闭，跳过下一工作日 1002 补排")
            return
        }
        scheduleNextWorkdayAlarms(context, includeClockIn = false, includeClockOut = true)
    }

    /**
     * 滚动保底的覆盖范围决策（纯函数，可单元测试）。
     * 关键不变量：上班卡闭环时 includeClockOut 必须为 false——
     * 今天的下班闹钟（requestCode 1002）尚未触发，绝不能被提前覆盖。
     */
    enum class FallbackScope(val includeClockIn: Boolean, val includeClockOut: Boolean) {
        /**
         * 仅补下一工作日上班保底。
         * 两种场景复用：上班卡闭环后（今天 1002 尚未触发，不能覆盖）；或下班开关关闭时下班卡闭环（无需再排下班）。
         */
        CLOCK_IN_ONLY(true, false),
        /** 补下一工作日上班+下班保底（下班卡闭环后） */
        BOTH(true, true)
    }

    /**
     * 纯函数：根据打卡类型判定滚动保底覆盖范围；非正式类型（测试等）返回 null 表示不布防。
     * ⚠ 兼容垫片：等价于 clockOutEnabled=true，会绕过下班开关门控，仅保留给既有测试的兼容性用例。
     * 生产代码请用双参版本 resolveRollingFallbackScope(clockType, clockOutEnabled)。
     */
    @Deprecated(
        "仅供既有测试兼容（默认视为下班已启用），生产请用双参 resolveRollingFallbackScope(clockType, clockOutEnabled)",
        ReplaceWith("resolveRollingFallbackScope(clockType, true)")
    )
    fun resolveRollingFallbackScope(clockType: String): FallbackScope? =
        resolveRollingFallbackScope(clockType, clockOutEnabled = true)

    /**
     * 纯函数：结合下班启用开关判定滚动保底覆盖范围。
     * clockOutEnabled == false 时，下班卡闭环也只需补下一工作日上班保底（复用 CLOCK_IN_ONLY），
     * 且上班卡闭环永远返回 CLOCK_IN_ONLY，锁死「上班闭环不得覆盖今天 1002」不变量。
     */
    fun resolveRollingFallbackScope(clockType: String, clockOutEnabled: Boolean): FallbackScope? = when (clockType) {
        Constants.CLOCK_TYPE_CLOCK_IN -> FallbackScope.CLOCK_IN_ONLY
        Constants.CLOCK_TYPE_CLOCK_OUT -> if (clockOutEnabled) FallbackScope.BOTH else FallbackScope.CLOCK_IN_ONLY
        else -> null
    }

    /**
     * S#7（五轮）：下班补排（scheduleNextWorkdayClockOutInAdvance）的覆盖范围纯函数快照。
     * 关键不变量：includeClockIn 恒为 false（下班专用补排绝不触碰上班 1001），测试可钉死。
     */
    internal fun clockOutRecoveryScope(): Pair<Boolean, Boolean> = false to true

    /**
     * S#7（五轮）：给定下班开关状态时的完整滚动保底范围（纯函数，供测试断言「任何下班补排 includeClockIn 恒 false」）。
     */
    internal fun fullFallbackScope(clockOutEnabled: Boolean): FallbackScope =
        if (clockOutEnabled) FallbackScope.BOTH else FallbackScope.CLOCK_IN_ONLY

    /**
     * 滚动保底：每次打卡流程闭环后（无论已确认/未确认/拉起失败）立即为「下一个工作日」下发保底闹钟，
     * 将无闹钟保护的空窗期从最长约 63 小时（周五傍晚→周一凌晨）压缩到 24 小时以内。
     *
     * 注意 requestCode 占用语义（1001=上班 / 1002=下班）：
     * - 上班卡闭环后：今天的下班闹钟（1002）尚未触发，绝不能覆盖，只补下一工作日的上班保底；
     * - 下班卡闭环后：今天两个闹钟均已触发，可安全补下一工作日的上班+下班保底。
     */
    fun scheduleRollingFallbackAfterClock(context: Context, clockType: String) {
        val scope = resolveRollingFallbackScope(clockType, LocalScheduleManager.isClockOutEnabled(context)) ?: return // 测试卡等非正式类型不触发保底
        scheduleNextWorkdayAlarms(context, scope.includeClockIn, scope.includeClockOut)
    }

    private fun scheduleNextWorkdayAlarms(context: Context, includeClockIn: Boolean, includeClockOut: Boolean) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (AlarmPermissionWarner.warnIfExactAlarmDenied(context, "scheduleNextWorkdayAlarms")) return

        val (mStartHour, mStartMin, mEndHour, mEndMin) = parseTimeConfigRange(
            context,
            LocalScheduleManager.KEY_MORNING_START, LocalScheduleManager.KEY_MORNING_END,
            Constants.DEFAULT_MORNING_START, Constants.DEFAULT_MORNING_END,
            rangeTag = "上午"
        )

        val mStartTotalMins = mStartHour * 60 + mStartMin
        val mEndTotalMins = mEndHour * 60 + mEndMin
        val mDiff = (mEndTotalMins - mStartTotalMins).coerceAtLeast(0)

        // 读取下班配置（默认取 Constants.DEFAULT_AFTERNOON_*）
        val (aStartHour, aStartMin, aEndHour, aEndMin) = parseTimeConfigRange(
            context,
            LocalScheduleManager.KEY_AFTERNOON_START, LocalScheduleManager.KEY_AFTERNOON_END,
            Constants.DEFAULT_AFTERNOON_START, Constants.DEFAULT_AFTERNOON_END,
            rangeTag = "下午"
        )

        val aStartTotalMins = aStartHour * 60 + aStartMin
        val aEndTotalMins = aEndHour * 60 + aEndMin
        val aDiff = (aEndTotalMins - aStartTotalMins).coerceAtLeast(0)

        val calendar = Calendar.getInstance()
        // 从明天开始搜索未来最多 7 天
        for (i in 1..7) {
            calendar.add(Calendar.DAY_OF_YEAR, 1)
            val status = com.lark.autoclock.utils.LocalScheduleManager.getWorkdayStatusForCalendar(context, calendar)
            if (status == com.lark.autoclock.utils.LocalScheduleManager.WorkdayStatus.WORKDAY) {
                if (includeClockIn) {
                    // 上班打卡保底闹钟（使用 clone 避免修改循环中的 calendar）
                    val clockInMinuteOffset = if (mDiff > 0) Random.nextInt(0, mDiff + 1) else 0
                    val clockInCal = (calendar.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, mStartHour)
                        set(Calendar.MINUTE, mStartMin + clockInMinuteOffset)
                        set(Calendar.SECOND, Random.nextInt(0, 60))
                        set(Calendar.MILLISECOND, 0)
                    }
                    setExactAlarm(context, alarmManager, Constants.RequestCode.CLOCK_IN_MAIN, clockInCal.timeInMillis, Constants.CLOCK_TYPE_CLOCK_IN, Constants.ALARM_SOURCE_FALLBACK)
                    Log.d("AutoClock", "【滚动保底】已预先下发最近工作日上班打卡保底闹钟: ${clockInCal.time}")
                }

                if (includeClockOut) {
                    // 下班打卡保底闹钟
                    val clockOutMinuteOffset = if (aDiff > 0) Random.nextInt(0, aDiff + 1) else 0
                    val clockOutCal = (calendar.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, aStartHour)
                        set(Calendar.MINUTE, aStartMin + clockOutMinuteOffset)
                        set(Calendar.SECOND, Random.nextInt(0, 60))
                        set(Calendar.MILLISECOND, 0)
                    }
                    setExactAlarm(context, alarmManager, Constants.RequestCode.CLOCK_OUT_MAIN, clockOutCal.timeInMillis, Constants.CLOCK_TYPE_CLOCK_OUT, Constants.ALARM_SOURCE_FALLBACK)
                    Log.d("AutoClock", "【滚动保底】已预先下发最近工作日下班打卡保底闹钟: ${clockOutCal.time}")
                }

                break
            }
        }
    }

    /**
     * 为今天计算并设置带有随机防作弊延迟的打卡精准闹钟
     */
    fun scheduleTodayClockActions(context: Context, allowCompensate: Boolean = true) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (AlarmPermissionWarner.warnIfExactAlarmDenied(context, "scheduleTodayClockActions")) return

        // 读取上班配置（默认取 Constants.DEFAULT_MORNING_*）
        val (mStartHour, mStartMin, mEndHour, mEndMin) = parseTimeConfigRange(
            context,
            LocalScheduleManager.KEY_MORNING_START, LocalScheduleManager.KEY_MORNING_END,
            Constants.DEFAULT_MORNING_START, Constants.DEFAULT_MORNING_END,
            rangeTag = "上午"
        )

        // 计算上班随机偏移区间 (分钟)
        val mStartTotalMins = mStartHour * 60 + mStartMin
        val mEndTotalMins = mEndHour * 60 + mEndMin
        val mDiff = (mEndTotalMins - mStartTotalMins).coerceAtLeast(0)
        val clockInMinuteOffset = if (mDiff > 0) Random.nextInt(0, mDiff + 1) else 0

        val clockInCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, mStartHour)
            set(Calendar.MINUTE, mStartMin + clockInMinuteOffset)
            set(Calendar.SECOND, Random.nextInt(0, 60))
            set(Calendar.MILLISECOND, 0)
        }

        // 上班决策（路径与顺序保持不变）
        if (isClockAlreadyCompletedToday(context, Constants.CLOCK_TYPE_CLOCK_IN)) {
            Log.d("AutoClock", "今日上班卡已确认完成，跳过排班/补偿")
            ScheduleLogger.log(context, "今日上班卡已确认完成，跳过排班/补偿（防重复打卡）")
        } else when (resolveClockInAction(clockInCal.timeInMillis, System.currentTimeMillis())) {
            ClockAction.SCHEDULE -> {
                setExactAlarm(context, alarmManager, Constants.RequestCode.CLOCK_IN_MAIN, clockInCal.timeInMillis, Constants.CLOCK_TYPE_CLOCK_IN, Constants.ALARM_SOURCE_OFFICIAL)
                Log.d("AutoClock", "今天上班打卡已随机安排在: ${clockInCal.time}")
            }
            ClockAction.COMPENSATE -> {
                Log.w("AutoClock", "上班打卡随机时间已过，但在11:30之前，触发即时补打卡流程")
                triggerImmediateClock(context, Constants.CLOCK_TYPE_CLOCK_IN)
            }
            ClockAction.SKIP -> {
                Log.w("AutoClock", "上班打卡随机时间已过且超过11:30补偿截止线，跳过")
            }
        }

        // 下班段（含独立开关门控）已抽为独立出口 armClockOutToday，保证只关/只开下班时不触碰 1001。
        // Warning #11：复用入口已取得的 AlarmManager 句柄与已通过的权限探测结果，消除二次 binder 探测：
        // 入口 warnIfExactAlarmDenied 若缺失已 return，能走到此处的权限必然存在。
        armClockOutToday(context, alarmManager, permissionCheckDone = true, allowCompensate = allowCompensate)
    }

    /**
     * 下班今日排班独立出口：停用短路 → 今日已完成短路 → 显式休息日短路 → 权限探测 → 读 afternoon 配置 → 随机偏移
     * → resolveArmClockOutDecision 决策 → 排 1002 / COMPENSATE / 跳过。完全独立于上班链路（1001），
     * 供开关「开启」分支单独调用。
     * S#4（五轮）：disabled 短路排在权限探测、配置读取与消耗 PRNG 之前；
     * completed/RESTDAY 仍读一次时段以复用 decision 输入（不再 imperative return 旁路）。
     * 内部自校验工作日（Warning #10）：仅显式休息日（RESTDAY）跳过，UNKNOWN 降级按 fail-open 照排，
     * 与上班侧「宁多打勿漏打」对称；调用方无需重复判定（既有判定保留亦无害，属双重保险）。
     *
     * W#1：[allowCompensate] = false 时，COMPENSATE 分支降级为 scheduleNextWorkdayClockOutInAdvance，
     * 防止 UI 手动开启开关时即时补打下班卡（用户不可撤销）。定时/开机等内部路径保持默认 true。
     * S#9：返回 ArmDecision，供调用方按返回值选 Toast 文案，消除独立边界推导。
     */
    fun armClockOutToday(context: Context, allowCompensate: Boolean = true): ArmDecision = armClockOutToday(
        context,
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager,
        permissionCheckDone = false,
        allowCompensate = allowCompensate,
    )

    /**
     * 纯函数：armClockOutToday 的休息日短路判定（无 Context 依赖，可单测钉死 fail-open 语义）。
     * 仅显式 RESTDAY 跳过；WORKDAY / UNKNOWN 均继续排班——UNKNOWN 降级时按「宁多打勿漏打」
     * 与上班侧保持对称，不得静默拒排下班。
     * internal 仅为供单测；生产代码请走 armClockOutToday 入口。
     */
    internal fun shouldSkipArmClockOutToday(status: LocalScheduleManager.WorkdayStatus): Boolean =
        status == LocalScheduleManager.WorkdayStatus.RESTDAY

    /**
     * 内部快速路径重载（Warning #11）：供 scheduleTodayClockActions 等已持有 AlarmManager 句柄、
     * 且已完成同款权限探测的调用方复用，消除重复的 getSystemService binder 调用与二次探测。
     * @param permissionCheckDone true = 调用方已确认精确闹钟权限存在，本函数跳过 warnIfExactAlarmDenied；
     * 外部调用请走上方公开签名。
     * W#1：[allowCompensate] = false 时 COMPENSATE 降级为下一工作日保底。
     * Critical 1（四轮）：只调一次 computeTodayClockOutCalendar 得唯一 clockOutCal，
     * SCHEDULE 分支复用同一实例，绝不二次抽取（旧 bug：两次各消耗 Random，A≠B，B 可能为过去时刻）。
     * S#9：返回 ArmDecision，供 MainActivity 依返回值选 Toast 文案。
     */
    internal fun armClockOutToday(context: Context, alarmManager: AlarmManager, permissionCheckDone: Boolean, allowCompensate: Boolean = true): ArmDecision {
        val clockOutEnabled = LocalScheduleManager.isClockOutEnabled(context)
        val completedToday = isClockAlreadyCompletedToday(context, Constants.CLOCK_TYPE_CLOCK_OUT)
        val status = LocalScheduleManager.getTodayWorkdayStatus(context)

        // S#5（五轮）：disabled 短路返回 DISABLED（与 SKIP 区分，供 Toast 枚举映射）
        if (!clockOutEnabled) {
            Log.d("AutoClock", "下班打卡已停用，跳过 1002 排班/补偿")
            return ArmDecision.DISABLED
        }

        // Critical 1（四轮）：completedToday / RESTDAY 不再 imperative return 旁路，
        // 一律纳入 decision 计算——resolveArmClockOutDecision 的输入来自真实数据源，测试可约束生产路径。
        // 权限探测放在 completedToday / RESTDAY 判定之后，避免休息日/已完成场景误推告警通知。
        val permissionMissing = if (completedToday || shouldSkipArmClockOutToday(status)) {
            false // 已完成或休息日：跳过权限探测（无通知副作用），decision 会返回 NEXT_WORKDAY
        } else {
            !permissionCheckDone && AlarmPermissionWarner.warnIfExactAlarmDenied(context, "armClockOutToday")
        }

        // Critical 1（四轮）：只调一次 computeTodayClockOutCalendar 得唯一 clockOutCal，
        // 用 clockOutCal.timeInMillis 算 resolveClockOutAction 喂给 resolveArmClockOutDecision；
        // when(decision) 分派，SCHEDULE 分支复用同一 clockOutCal，绝不二次抽取。
        val clockOutCal = computeTodayClockOutCalendar(context)
        // Warning 3（五轮）：采集 now 一次，透传给 resolveClockOutAction 与 setExactAlarm，消除双时钟竞态。
        val now = System.currentTimeMillis()
        val scheduledAction = if (permissionMissing) ClockAction.SKIP
            else resolveClockOutAction(clockOutCal.timeInMillis, now)

        val decision = resolveArmClockOutDecision(
            clockOutEnabled = true,     // 已短路
            completedToday = completedToday, // 真实来自 isClockAlreadyCompletedToday，不再硬编码 false
            status = status,            // 非 RESTDAY 时透传（RESTDAY 已在 decision 内走 shouldSkipArmClockOutToday）
            permissionMissing = permissionMissing,
            scheduledAction = scheduledAction
        )

        when (decision) {
            ArmDecision.NEXT_WORKDAY -> {
                // completed / RESTDAY / permissionMissing 均走此分支
                // Warning #3（四轮）：下班专用补排，杜绝重抽上班 1001
                scheduleNextWorkdayClockOutInAdvance(context)
            }
            ArmDecision.SCHEDULE -> {
                // Critical 1（四轮）：复用同一 clockOutCal，绝不二次抽取；Warning 3（五轮）：透传 now 消除竞态
                setExactAlarm(context, alarmManager, Constants.RequestCode.CLOCK_OUT_MAIN, clockOutCal.timeInMillis, Constants.CLOCK_TYPE_CLOCK_OUT, Constants.ALARM_SOURCE_OFFICIAL, now)
                Log.d("AutoClock", "今天下班打卡已随机安排在: ${clockOutCal.time}")
            }
            ArmDecision.COMPENSATE -> {
                if (allowCompensate) {
                    Log.w("AutoClock", "下班打卡随机时间已过，但在22:00之前，触发即时补打卡流程")
                    triggerImmediateClock(context, Constants.CLOCK_TYPE_CLOCK_OUT)
                } else {
                    // W#1：UI 手动开启不允许即时补打，降级为下一工作日保底
                    // Warning #3（四轮）：下班专用补排，杜绝重抽上班 1001
                    Log.d("AutoClock", "下班打卡随机时间已过，allowCompensate=false，降级为下一工作日保底")
                    scheduleNextWorkdayClockOutInAdvance(context)
                }
            }
            ArmDecision.SKIP -> {
                // S#8：SKIP 分支兜底下一工作日（原只 Log.w，不排今日也不补下一工作日）
                Log.w("AutoClock", "下班打卡随机时间已过且超过22:00补偿截止线，跳过")
                scheduleNextWorkdayClockOutInAdvance(context)
            }
            ArmDecision.DISABLED -> {
                // S#5（五轮）：不可达分支——disabled 已在 L571-574 短路返回 DISABLED，
                // 不会进入 when 分派。Kotlin 枚举穷尽要求必须处理。
                throw IllegalStateException("DISABLED 不应到达 when 分派（已在入口短路）")
            }
        }
        return decision
    }

    /** 纯函数：armClockOutToday 入口短路决策（S#7），无 Context 依赖，可单测真值表钉死。 */
    internal fun resolveArmClockOutDecision(
        clockOutEnabled: Boolean,
        completedToday: Boolean,
        status: LocalScheduleManager.WorkdayStatus,
        permissionMissing: Boolean,
        scheduledAction: ClockAction
    ): ArmDecision {
        if (!clockOutEnabled) return ArmDecision.DISABLED
        if (completedToday) return ArmDecision.NEXT_WORKDAY
        if (shouldSkipArmClockOutToday(status)) return ArmDecision.NEXT_WORKDAY
        if (permissionMissing) return ArmDecision.NEXT_WORKDAY
        return when (scheduledAction) {
            ClockAction.SCHEDULE -> ArmDecision.SCHEDULE
            ClockAction.COMPENSATE -> ArmDecision.COMPENSATE
            ClockAction.SKIP -> ArmDecision.SKIP
        }
    }

    /** 辅助：计算今日下班随机时刻（从配置读取 + 随机偏移） */
    private fun computeTodayClockOutCalendar(context: Context): Calendar {
        val (aStartHour, aStartMin, aEndHour, aEndMin) = parseTimeConfigRange(
            context,
            LocalScheduleManager.KEY_AFTERNOON_START, LocalScheduleManager.KEY_AFTERNOON_END,
            Constants.DEFAULT_AFTERNOON_START, Constants.DEFAULT_AFTERNOON_END,
            rangeTag = "下午"
        )
        val aDiff = (aEndHour * 60 + aEndMin - (aStartHour * 60 + aStartMin)).coerceAtLeast(0)
        val offset = if (aDiff > 0) Random.nextInt(0, aDiff + 1) else 0
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, aStartHour)
            set(Calendar.MINUTE, aStartMin + offset)
            set(Calendar.SECOND, Random.nextInt(0, 60))
            set(Calendar.MILLISECOND, 0)
        }
    }

    private fun triggerImmediateClock(context: Context, clockType: String) {
        val intent = Intent(context, ClockActionReceiver::class.java)
        intent.putExtra(Constants.EXTRA_CLOCK_TYPE, clockType)
        intent.putExtra(Constants.EXTRA_ALARM_SOURCE, Constants.ALARM_SOURCE_IMMEDIATE)
        context.sendBroadcast(intent)
    }

    /**
     * 延迟重试 requestCode 基址：下班沿用 2000（兼容升级前已在途的旧闹钟），上班分桶至 2100。
     * 非正式类型（测试卡等）归入上班段——它们不进入 cancelClockOutAlarms 的撤销集合，行为与分桶前等价且更安全。
     * internal 仅为供单测钉死分桶真值表；生产代码请走 scheduleDelayedClockInRetry / cancelClockOutAlarms 入口。
     */
    internal fun delayedRetryBase(clockType: String): Int =
        if (clockType == Constants.CLOCK_TYPE_CLOCK_OUT) Constants.RequestCode.DELAYED_RETRY_CLOCK_OUT_BASE
        else Constants.RequestCode.DELAYED_RETRY_CLOCK_IN_BASE

    /** 未确认重试 requestCode 基址：下班沿用 3000，上班分桶至 3100（分桶理由同 delayedRetryBase）。 */
    internal fun unconfirmedRetryBase(clockType: String): Int =
        if (clockType == Constants.CLOCK_TYPE_CLOCK_OUT) Constants.RequestCode.UNCONFIRMED_RETRY_CLOCK_OUT_BASE
        else Constants.RequestCode.UNCONFIRMED_RETRY_CLOCK_IN_BASE

    /**
     * 调度延迟全量重试：当 3 次即时重试全部失败后，通过 AlarmManager 在 DELAYED_RETRY_INTERVAL_MS (60s)
     * 后重新触发整个打卡流程（ClockActionReceiver → WakeActivity → AccessibilityService）。
     * 使用 setAlarmClock 确保 Doze 穿透，与正常打卡闹钟同等优先级。
     *
     * @param currentRetryCount 当前已执行的延迟重试次数 (0-based)
     */
    fun scheduleDelayedClockInRetry(context: Context, clockType: String, currentRetryCount: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val nextRetryCount = currentRetryCount + 1
        val requestCode = delayedRetryBase(clockType) + currentRetryCount  // 按 clockType 分桶，避免与上班/下班链互相撤销

        val intent = Intent(context, ClockActionReceiver::class.java).apply {
            putExtra(Constants.EXTRA_CLOCK_TYPE, clockType)
            putExtra(Constants.EXTRA_DELAYED_RETRY_COUNT, nextRetryCount)
            putExtra(Constants.EXTRA_ALARM_SOURCE, Constants.ALARM_SOURCE_DELAYED_RETRY)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerAt = System.currentTimeMillis() + Constants.DELAYED_RETRY_INTERVAL_MS

        if (AlarmPermissionWarner.warnIfExactAlarmDenied(context, "scheduleDelayedClockInRetry")) return

        dispatchAlarmClock(context, alarmManager, requestCode, triggerAt, pendingIntent)
        Log.d("AutoClock", "已调度延迟重试 #${nextRetryCount}/${Constants.DELAYED_RETRY_COUNT}: ${clockType}, " +
                "将在 ${Constants.DELAYED_RETRY_INTERVAL_MS / 1000}s 后触发")
    }

    /**
     * 判定是否应当进行未确认打卡自动重试：
     * 1. 仅对正式打卡类型（上班、下班）触发自动重试，调试测试类型（如"测试"）不自动排班；
     * 2. 当前已执行重试次数未达到上限 (MAX_UNCONFIRMED_RETRY_COUNT)。
     */
    fun shouldScheduleUnconfirmedRetry(
        clockType: String,
        currentRetryCount: Int,
        maxRetry: Int = Constants.MAX_UNCONFIRMED_RETRY_COUNT
    ): Boolean {
        val isNormalClock = clockType == Constants.CLOCK_TYPE_CLOCK_IN || clockType == Constants.CLOCK_TYPE_CLOCK_OUT
        return isNormalClock && currentRetryCount < maxRetry
    }

    /**
     * 调度极速打卡未确认时的延迟重试：
     * 飞书拉起后在 45s 内未检测到打卡成功确认文字时，
     * 通过 AlarmManager 在 UNCONFIRMED_RETRY_INTERVAL_MS (3分钟) 后
     * 重新触发整个打卡流程（ClockActionReceiver → WakeActivity → AccessibilityService）。
     * 使用 setAlarmClock 确保 Doze 深度休眠穿透。
     *
     * @param nextRetryCount 下一次重试计数 (1-based)
     */
    fun scheduleUnconfirmedClockInRetry(context: Context, clockType: String, nextRetryCount: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val requestCode = unconfirmedRetryBase(clockType) + nextRetryCount  // 按 clockType 分桶，避免与上班/下班链互相撤销

        val intent = Intent(context, ClockActionReceiver::class.java).apply {
            putExtra(Constants.EXTRA_CLOCK_TYPE, clockType)
            putExtra(Constants.EXTRA_UNCONFIRMED_RETRY_COUNT, nextRetryCount)
            putExtra(Constants.EXTRA_ALARM_SOURCE, Constants.ALARM_SOURCE_UNCONFIRMED_RETRY)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val triggerAt = System.currentTimeMillis() + Constants.UNCONFIRMED_RETRY_INTERVAL_MS

        if (AlarmPermissionWarner.warnIfExactAlarmDenied(context, "scheduleUnconfirmedClockInRetry")) return

        dispatchAlarmClock(context, alarmManager, requestCode, triggerAt, pendingIntent)
        Log.d("AutoClock", "已调度未确认自动重试 #${nextRetryCount}/${Constants.MAX_UNCONFIRMED_RETRY_COUNT}: ${clockType}, " +
                "将在 ${Constants.UNCONFIRMED_RETRY_INTERVAL_MS / 1000}s 后触发")
    }

    private fun setExactAlarm(
        context: Context, alarmManager: AlarmManager, requestCode: Int,
        timeInMillis: Long, clockType: String, source: String, now: Long = System.currentTimeMillis()
    ) {
        val intent = Intent(context, ClockActionReceiver::class.java)
        intent.putExtra(Constants.EXTRA_CLOCK_TYPE, clockType)
        intent.putExtra(Constants.EXTRA_ALARM_SOURCE, source)
        val pendingIntent = PendingIntent.getBroadcast(
            context, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (AlarmPermissionWarner.warnIfExactAlarmDenied(context, "setExactAlarm")) return

        // Warning 3（五轮）：过期闹钟纵深防护——triggerAt <= now 时按 clockType 选对动作函数，
        // 补 ScheduleLogger 记录，且 CLOCK_OUT 过期时兜底补排下一工作日 1002（不空窗）。
        if (timeInMillis <= now) {
            val overdueAction = if (clockType == Constants.CLOCK_TYPE_CLOCK_IN)
                resolveClockInAction(timeInMillis, now) else resolveClockOutAction(timeInMillis, now)
            Log.w("AutoClock", "setExactAlarm 纵深防护：计算时刻已过 ($clockType @ $timeInMillis, now=$now)，动作=$overdueAction，拒绝下发过期闹钟")
            ScheduleLogger.log(context, "闹钟时刻已过未下发: $clockType @ ${formatTime(timeInMillis)}，决策=$overdueAction")
            // CLOCK_OUT 今日 1002 过期时兜底补排下一工作日（不空窗）
            if (clockType == Constants.CLOCK_TYPE_CLOCK_OUT) {
                scheduleNextWorkdayClockOutInAdvance(context)
            }
            return
        }

        dispatchAlarmClock(context, alarmManager, requestCode, timeInMillis, pendingIntent)
        Log.d("AutoClock", "已通过 setAlarmClock 成功下发高优先级闹钟: $clockType @ $timeInMillis")
        ScheduleLogger.log(context, "已下发${source}闹钟: $clockType @ ${formatTime(timeInMillis)}")
    }
}
