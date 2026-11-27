package com.lark.autoclock.utils

import android.content.Context
import android.util.Log
import com.lark.autoclock.Constants
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object LocalScheduleManager {
    private const val PREFS_NAME = "AutoClockPrefs"
    private const val KEY_EXCEPTIONS = "schedule_exceptions"
    private val exceptionLock = Any()

    // ===== 打卡时段配置键（收敛魔术字符串，供 UI 与调度层统一引用，勿再散落裸字面量） =====
    const val KEY_MORNING_START = "morning_start"
    const val KEY_MORNING_END = "morning_end"
    const val KEY_AFTERNOON_START = "afternoon_start"
    const val KEY_AFTERNOON_END = "afternoon_end"
    /** 下班打卡独立启用开关，默认 true（与旧版行为一致，老用户升级零感知） */
    const val KEY_CLOCKOUT_ENABLED = "clockout_enabled"

    // ===== 工作日周期勾选键 =====
    const val KEY_CYCLE_MON = "cycle_mon"
    const val KEY_CYCLE_TUE = "cycle_tue"
    const val KEY_CYCLE_WED = "cycle_wed"
    const val KEY_CYCLE_THU = "cycle_thu"
    const val KEY_CYCLE_FRI = "cycle_fri"
    const val KEY_CYCLE_SAT = "cycle_sat"
    const val KEY_CYCLE_SUN = "cycle_sun"

    /**
     * 工作日周期键，索引顺序固定为 0=周一 … 6=周日。
     * 全项目唯一来源：配置弹窗、周摘要、基础周期判定均引用此列表，
     * 避免 "cycle_xxx" 裸字面量与默认值在多处重复维护。
     */
    val cycleKeys = listOf(
        KEY_CYCLE_MON, KEY_CYCLE_TUE, KEY_CYCLE_WED, KEY_CYCLE_THU,
        KEY_CYCLE_FRI, KEY_CYCLE_SAT, KEY_CYCLE_SUN
    )

    /** 与 cycleKeys 一一对应的默认勾选：周一至周五上班，周六周日休息 */
    val cycleDefaults = listOf(true, true, true, true, true, false, false)

    /** 按周期索引（0=周一…6=周日）取默认值，UI 与调度共用同一来源 */
    fun getCycleDefault(dayIndex: Int): Boolean = cycleDefaults[dayIndex]

    /**
     * Calendar.DAY_OF_WEEK（1=周日…7=周六）映射到 cycleKeys/cycleDefaults 索引（0=周一…6=周日）。
     * 入参边界校验：Calendar.DAY_OF_WEEK 恒在 SUNDAY(1)..SATURDAY(7) 区间，越界值（如未初始化为 0）
     * 会被 (x + 5) % 7 静默映射成错误周期，故直接 fail-fast 抛 IllegalArgumentException 暴露编程错误。
     */
    fun dayOfWeekToCycleIndex(calendarDayOfWeek: Int): Int {
        require(calendarDayOfWeek in Calendar.SUNDAY..Calendar.SATURDAY) {
            "invalid Calendar.DAY_OF_WEEK: $calendarDayOfWeek"
        }
        return (calendarDayOfWeek + 5) % 7
    }

    /**
     * 读取打卡时段配置（HH:mm）；读不到时回退到 Constants.DEFAULT_* 默认值。
     *
     * 错误策略：未知 key 属调用方编程错误，立即抛出 IllegalArgumentException（不降级成默认值），
     * 以便在调用点而非下游 int 解析处定位缺陷；调用方只应捕获数据格式类可恢复异常。
     */
    fun getTimeConfig(context: Context, key: String): String {
        // 输入边界校验：空白 key 必然是调用错误（与下方未知 key 同样抛 IllegalArgumentException）
        require(key.isNotBlank()) { "time config key must not be blank" }
        val default = when (key) {
            KEY_MORNING_START -> Constants.DEFAULT_MORNING_START
            KEY_MORNING_END -> Constants.DEFAULT_MORNING_END
            KEY_AFTERNOON_START -> Constants.DEFAULT_AFTERNOON_START
            KEY_AFTERNOON_END -> Constants.DEFAULT_AFTERNOON_END
            // 未知 key 属调用方编程错误：立即抛出，避免把空串推迟到下游 int 解析才炸（错误更难定位）
            else -> throw IllegalArgumentException("unknown time config key: $key")
        }
        val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, default)
        // null（理论上仅发生于持久化层异常）与空白脏数据统一视为未配置回退默认值，
        // 避免把明显非法的值递到调度层才报 NumberFormatException
        return stored?.takeIf { it.isNotBlank() } ?: default
    }

    /**
     * 写入打卡时段配置（HH:mm）。
     */
    fun putTimeConfig(context: Context, key: String, value: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(key, value).apply()
    }

    /** 下班打卡是否启用（默认启用） */
    fun isClockOutEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CLOCKOUT_ENABLED, true)

    /**
     * 设置下班打卡启用状态。
     * 仅在状态真正跃迁（新旧值不同）时落盘并写一条调度日志——热路径（每次排班）不再重复刷日志。
     */
    fun setClockOutEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val old = prefs.getBoolean(KEY_CLOCKOUT_ENABLED, true)
        if (old == enabled) return
        prefs.edit().putBoolean(KEY_CLOCKOUT_ENABLED, enabled).apply()
        ScheduleLogger.log(
            context,
            "下班打卡开关切换: ${if (old) "开启" else "关闭"} → ${if (enabled) "开启" else "关闭"}" +
                "（${if (enabled) "开启，排班由调度层执行" else "关闭，撤销动作由调度层执行"}）"
        )
    }

    enum class WorkdayStatus {
        WORKDAY, RESTDAY, UNKNOWN
    }

    /**
     * 判断今天是否需要打卡（基于本地基础周期 + 例外日期配置）
     */
    fun getTodayWorkdayStatus(context: Context): WorkdayStatus {
        return getWorkdayStatusForCalendar(context, Calendar.getInstance())
    }

    /**
     * 判断指定 Calendar 日期是否需要打卡（基于本地基础周期 + 例外日期配置）
     */
    fun getWorkdayStatusForCalendar(context: Context, calendar: Calendar): WorkdayStatus {
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(calendar.time)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // 1. 检查是否在例外列表中
        val exceptionsStr = prefs.getString(KEY_EXCEPTIONS, "{}") ?: "{}"
        try {
            val exceptionsObj = JSONObject(exceptionsStr)
            if (exceptionsObj.has(dateStr)) {
                val status = exceptionsObj.getString(dateStr)
                Log.d("AutoClock", "日期 ($dateStr) 匹配到例外规则: $status")
                return if (status == "WORK") WorkdayStatus.WORKDAY else WorkdayStatus.RESTDAY
            }
        } catch (e: Exception) {
            Log.e("AutoClock", "解析例外配置失败: ${e.message}")
        }

        // 2. 检查基础周期
        val dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK)

        val idx = dayOfWeekToCycleIndex(dayOfWeek)
        val isWorkday = prefs.getBoolean(cycleKeys[idx], getCycleDefault(idx))

        val weekdayDisplay = when (dayOfWeek) {
            Calendar.MONDAY -> "星期一"
            Calendar.TUESDAY -> "星期二"
            Calendar.WEDNESDAY -> "星期三"
            Calendar.THURSDAY -> "星期四"
            Calendar.FRIDAY -> "星期五"
            Calendar.SATURDAY -> "星期六"
            Calendar.SUNDAY -> "星期日"
            else -> "未知"
        }
        Log.d("AutoClock", "日期 ($dateStr, $weekdayDisplay) 基础周期判定: ${if (isWorkday) "上班" else "休息"}")
        return if (isWorkday) WorkdayStatus.WORKDAY else WorkdayStatus.RESTDAY
    }

    /**
     * 添加或更新例外日期
     * @param dateStr 格式 "yyyy-MM-dd"
     * @param isWorkday true 为强制上班，false 为强制休息
     */
    fun addException(context: Context, dateStr: String, isWorkday: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(exceptionLock) {
            val exceptionsStr = prefs.getString(KEY_EXCEPTIONS, "{}") ?: "{}"
            try {
                val exceptionsObj = JSONObject(exceptionsStr)
                exceptionsObj.put(dateStr, if (isWorkday) "WORK" else "REST")
                prefs.edit().putString(KEY_EXCEPTIONS, exceptionsObj.toString()).apply()
            } catch (e: Exception) {
                Log.e("AutoClock", "保存例外配置失败: ${e.message}")
            }
        }
    }

    /**
     * 移除例外日期
     */
    fun removeException(context: Context, dateStr: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(exceptionLock) {
            val exceptionsStr = prefs.getString(KEY_EXCEPTIONS, "{}") ?: "{}"
            try {
                val exceptionsObj = JSONObject(exceptionsStr)
                exceptionsObj.remove(dateStr)
                prefs.edit().putString(KEY_EXCEPTIONS, exceptionsObj.toString()).apply()
            } catch (e: Exception) {
                Log.e("AutoClock", "移除例外配置失败: ${e.message}")
            }
        }
    }

    /**
     * 获取所有例外日期（用于 UI 展示）
     * 返回 Map<"yyyy-MM-dd", "WORK"/"REST">
     */
    fun getAllExceptions(context: Context): Map<String, String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val exceptionsStr = prefs.getString(KEY_EXCEPTIONS, "{}") ?: "{}"
        return try {
            val exceptionsObj = JSONObject(exceptionsStr)
            exceptionsObj.keys().asSequence()
                .associateWith { exceptionsObj.getString(it) }
                .toSortedMap()
        } catch (e: Exception) {
            Log.e("AutoClock", "读取例外配置失败: ${e.message}")
            emptyMap()
        }
    }
}
