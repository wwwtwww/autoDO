package com.lark.autoclock.scheduler

import com.lark.autoclock.Constants
import com.lark.autoclock.utils.LocalScheduleManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * 调度链冗余组件的单元测试：
 * 1. computeNextDailySetupTime —— 凌晨主链时刻计算的边界语义
 * 2. computeBackupSetupTime —— 主备链严格配对关系
 * 3. resolveRollingFallbackScope —— 滚动保底覆盖范围（锁死「上班卡绝不覆盖 1002 下班闹钟」不变量）
 * 4. delayedRetryBase / unconfirmedRetryBase —— 重试 requestCode 按 clockType 分桶（消除跨链连带撤销）
 * 5. clockOutCancelRequestCodes —— 下班撤销集合单一事实来源（Suggestion #7，禁止测试侧重建）
 * 6. dayOfWeekToCycleIndex —— 周日/周六映射与非法入参防御（Suggestion #8）
 * 7. shouldSkipArmClockOutToday —— 下班入口休息日短路的 fail-open 对称语义（任务 #9）
 * 8. resolveArmClockOutDecision —— armClockOutToday 入口短路优先级真值表（S#7）
 */
class SchedulerRobustnessTest {

    private fun todayAt(hour: Int, minute: Int, second: Int = 0, millis: Int = 0): Long =
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, millis)
        }.timeInMillis

    private fun assertTimeIs(timeInMillis: Long, hour: Int, minute: Int) {
        val cal = Calendar.getInstance().apply { this.timeInMillis = timeInMillis }
        assertEquals(hour, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(minute, cal.get(Calendar.MINUTE))
        assertEquals(0, cal.get(Calendar.SECOND))
        assertEquals(0, cal.get(Calendar.MILLISECOND))
    }

    // ====================================================================================
    // computeNextDailySetupTime 边界测试
    // ====================================================================================

    @Test
    fun `nextDailySetup - 00_29 before deadline - returns today 00_30`() {
        val now = todayAt(0, 29)
        val result = ClockScheduler.computeNextDailySetupTime(now)
        assertEquals(todayAt(0, 30), result)
    }

    @Test
    fun `nextDailySetup - exactly 00_30_00_000 - rolls to tomorrow`() {
        // 闹钟时刻恰好等于当前时刻：已到期，必须顺延到明天，否则会立即触发/无效
        val now = todayAt(0, 30, 0, 0)
        val result = ClockScheduler.computeNextDailySetupTime(now)
        assertEquals(todayAt(0, 30) + 24 * 3600 * 1000L, result)
    }

    @Test
    fun `nextDailySetup - 00_30_00_500 just past - rolls to tomorrow`() {
        val now = todayAt(0, 30, 0, 500)
        val result = ClockScheduler.computeNextDailySetupTime(now)
        assertEquals(todayAt(0, 30) + 24 * 3600 * 1000L, result)
    }

    @Test
    fun `nextDailySetup - 00_35 main just fired - backup pairs to tomorrow 00_45 not today`() {
        // 回归：主链 00:30 触发后重武装时，备链必须是明天 00:45，绝不能落在今天
        val now = todayAt(0, 35)
        val mainAt = ClockScheduler.computeNextDailySetupTime(now)
        val backupAt = ClockScheduler.computeBackupSetupTime(mainAt)
        assertEquals(todayAt(0, 30) + 24 * 3600 * 1000L, mainAt)
        assertEquals(todayAt(0, 45) + 24 * 3600 * 1000L, backupAt)
    }

    @Test
    fun `nextDailySetup - 00_50 after backup window - rolls to tomorrow`() {
        val now = todayAt(0, 50)
        val result = ClockScheduler.computeNextDailySetupTime(now)
        assertEquals(todayAt(0, 30) + 24 * 3600 * 1000L, result)
    }

    @Test
    fun `nextDailySetup - 23_59 late night - rolls to tomorrow`() {
        val now = todayAt(23, 59)
        val result = ClockScheduler.computeNextDailySetupTime(now)
        assertEquals(todayAt(0, 30) + 24 * 3600 * 1000L, result)
    }

    @Test
    fun `nextDailySetup - 00_00 midnight - returns today 00_30`() {
        val now = todayAt(0, 0)
        val result = ClockScheduler.computeNextDailySetupTime(now)
        assertEquals(todayAt(0, 30), result)
    }

    // ====================================================================================
    // computeBackupSetupTime 主备配对关系
    // ====================================================================================

    @Test
    fun `backup pairing - always main plus configured offset`() {
        val mainAt = todayAt(0, 30)
        val backupAt = ClockScheduler.computeBackupSetupTime(mainAt)
        assertEquals(Constants.BACKUP_DAILY_SETUP_OFFSET_MINUTES * 60_000L, backupAt - mainAt)
        assertTimeIs(backupAt, 0, 30 + Constants.BACKUP_DAILY_SETUP_OFFSET_MINUTES)
    }

    // ====================================================================================
    // resolveRollingFallbackScope 覆盖范围决策
    // ====================================================================================

    @Test
    fun `fallback scope - clock in - covers only next workday clock in`() {
        val scope = ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_CLOCK_IN, clockOutEnabled = true)
        assertEquals(ClockScheduler.FallbackScope.CLOCK_IN_ONLY, scope)
        assertTrue(scope!!.includeClockIn)
        // 关键不变量：上班卡闭环时绝不能覆盖今天的下班闹钟（requestCode 1002 尚未触发）
        assertFalse(scope.includeClockOut)
    }

    @Test
    fun `fallback scope - clock out - covers both`() {
        // 下班卡闭环后今天两个闹钟均已触发，可安全补下一工作日的上班+下班
        val scope = ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_CLOCK_OUT, clockOutEnabled = true)
        assertEquals(ClockScheduler.FallbackScope.BOTH, scope)
        assertTrue(scope!!.includeClockIn)
        assertTrue(scope.includeClockOut)
    }

    @Test
    fun `fallback scope - test type - returns null`() {
        assertNull(ClockScheduler.resolveRollingFallbackScope("测试", clockOutEnabled = true))
    }

    @Test
    fun `fallback scope - unknown type - returns null`() {
        assertNull(ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_UNKNOWN, clockOutEnabled = true))
    }

    // ====================================================================================
    // 重试 requestCode 按 clockType 分桶（PendingIntent 身份只看 component + requestCode）
    // ====================================================================================

    private fun delayedCodes(clockType: String) =
        (0 until Constants.DELAYED_RETRY_COUNT).map { ClockScheduler.delayedRetryBase(clockType) + it }

    private fun unconfirmedCodes(clockType: String) =
        (1..Constants.MAX_UNCONFIRMED_RETRY_COUNT).map { ClockScheduler.unconfirmedRetryBase(clockType) + it }

    @Test
    fun `retry buckets - clock out keeps legacy segments for upgrade compatibility`() {
        // 下班侧必须沿用旧码段，否则升级前已在途的下班重试闹钟无法被 cancelClockOutAlarms 命中
        assertEquals(listOf(2000, 2001), delayedCodes(Constants.CLOCK_TYPE_CLOCK_OUT))
        assertEquals(listOf(3001), unconfirmedCodes(Constants.CLOCK_TYPE_CLOCK_OUT))
    }

    @Test
    fun `retry buckets - clock in codes never fall into the clock out cancel set`() {
        // 撤销集合直接取自生产侧单一事实来源（Suggestion #7），不再在测试侧重建，
        // 避免 1-based/0-based 段写反时「两份错误互相自证」仍然全绿
        val cancelSet = ClockScheduler.clockOutCancelRequestCodes().toSet()

        assertEquals(listOf(2100, 2101), delayedCodes(Constants.CLOCK_TYPE_CLOCK_IN))
        assertEquals(listOf(3101), unconfirmedCodes(Constants.CLOCK_TYPE_CLOCK_IN))

        // 关键不变量：关闭下班开关的撤销集合与上班在途重试码无交集，不能连带拆掉上班保险
        assertTrue(delayedCodes(Constants.CLOCK_TYPE_CLOCK_IN).none { it in cancelSet })
        assertTrue(unconfirmedCodes(Constants.CLOCK_TYPE_CLOCK_IN).none { it in cancelSet })
    }

    // ====================================================================================
    // clockOutCancelRequestCodes 撤销集合契约（Suggestion #7：钉死单一事实来源的真值）
    // ====================================================================================

    @Test
    fun `cancel set - single source nails exact expected codes`() {
        // DELAYED_RETRY_COUNT=2（0-based → 2000,2001）、MAX_UNCONFIRMED_RETRY_COUNT=1（1-based → 3001）
        // 若未来调整 Constants 次数，此断言必须同步更新，强制变更被显式审视
        assertEquals(
            setOf(1002, 2000, 2001, 3001),
            ClockScheduler.clockOutCancelRequestCodes().toSet()
        )
    }

    @Test
    fun `cancel set - no intersection with clock in code set`() {
        // 上班码集：主闹钟 1001 + 延迟重试 2100/2101 + 未确认重试 3101
        val clockInCodes = setOf(1001, 2100, 2101, 3101)
        assertTrue(ClockScheduler.clockOutCancelRequestCodes().none { it in clockInCodes })
    }

    @Test
    fun `retry buckets - informal clock types use the clock in segment`() {
        // 测试卡等非正式类型不进入下班撤销集合，归入上班段：与分桶前行为等价且不会被误拆
        assertEquals(2100, ClockScheduler.delayedRetryBase("测试"))
        assertEquals(3100, ClockScheduler.unconfirmedRetryBase("测试"))
    }

    // ====================================================================================
    // dayOfWeekToCycleIndex 映射与防御（Suggestion #8：Calendar.SUNDAY=1..SATURDAY=7 → 周一为 0 的周期索引）
    // ====================================================================================

    @Test
    fun `cycle index - sunday maps to last slot 6`() {
        assertEquals(6, LocalScheduleManager.dayOfWeekToCycleIndex(Calendar.SUNDAY))
    }

    @Test
    fun `cycle index - saturday maps to slot 5`() {
        assertEquals(5, LocalScheduleManager.dayOfWeekToCycleIndex(Calendar.SATURDAY))
    }

    @Test
    fun `cycle index - invalid day of week throws IllegalArgumentException`() {
        // require 边界校验：Calendar.DAY_OF_WEEK 合法域为 1..7，越界入参属编程错误必须抛出而非静默取模
        assertThrows(IllegalArgumentException::class.java) {
            LocalScheduleManager.dayOfWeekToCycleIndex(0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalScheduleManager.dayOfWeekToCycleIndex(8)
        }
    }

    // ====================================================================================
    // shouldSkipArmClockOutToday 休息日短路的 fail-open 语义（任务 #9：仅显式 RESTDAY 跳过）
    // ====================================================================================

    @Test
    fun `arm clock out skip - rest day only, unknown fails open like clock in side`() {
        // 显式休息日：绝不排当日 1002，也不触发 COMPENSATE 误打
        assertTrue(ClockScheduler.shouldSkipArmClockOutToday(LocalScheduleManager.WorkdayStatus.RESTDAY))
        // 工作日：正常排班
        assertFalse(ClockScheduler.shouldSkipArmClockOutToday(LocalScheduleManager.WorkdayStatus.WORKDAY))
        // 关键：UNKNOWN（状态未知/降级）必须 fail-open 照排，与上班侧「宁多打勿漏打」对称；
        // 若写成「!= WORKDAY 即跳过」，此断言即回归红线
        assertFalse(ClockScheduler.shouldSkipArmClockOutToday(LocalScheduleManager.WorkdayStatus.UNKNOWN))
    }

    // ====================================================================================
    // resolveArmClockOutDecision 短路优先级真值表（S#7：钉死纯函数决策顺序）
    // ====================================================================================

    @Test
    fun `arm decision - disabled takes priority over all other conditions`() {
        // S#5（五轮）：disabled 短路返回 DISABLED（与 SKIP 区分，供 Toast 枚举映射）
        for (completed in booleanArrayOf(true, false)) {
            for (status in LocalScheduleManager.WorkdayStatus.values()) {
                for (perm in booleanArrayOf(true, false)) {
                    for (action in ClockScheduler.ClockAction.values()) {
                        assertEquals(
                            "disabled + completed=$completed, status=$status, perm=$perm, action=$action",
                            ClockScheduler.ArmDecision.DISABLED,
                            ClockScheduler.resolveArmClockOutDecision(
                                clockOutEnabled = false, completedToday = completed,
                                status = status, permissionMissing = perm,
                                scheduledAction = action
                            )
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `arm decision - completed today returns NEXT_WORKDAY before permission check`() {
        // 关键不变量：今日已完成必须先于权限探测，避免重复推送告警
        for (perm in booleanArrayOf(true, false)) {
            for (action in ClockScheduler.ClockAction.values()) {
                assertEquals(
                    "completed + permMissing=$perm, action=$action → NEXT_WORKDAY",
                    ClockScheduler.ArmDecision.NEXT_WORKDAY,
                    ClockScheduler.resolveArmClockOutDecision(
                        clockOutEnabled = true, completedToday = true,
                        status = LocalScheduleManager.WorkdayStatus.WORKDAY,
                        permissionMissing = perm, scheduledAction = action
                    )
                )
            }
        }
    }

    @Test
    fun `arm decision - RESTDAY returns NEXT_WORKDAY before permission check`() {
        // 休息日短路必须先于权限探测
        for (perm in booleanArrayOf(true, false)) {
            for (action in ClockScheduler.ClockAction.values()) {
                assertEquals(
                    "RESTDAY + permMissing=$perm, action=$action → NEXT_WORKDAY",
                    ClockScheduler.ArmDecision.NEXT_WORKDAY,
                    ClockScheduler.resolveArmClockOutDecision(
                        clockOutEnabled = true, completedToday = false,
                        status = LocalScheduleManager.WorkdayStatus.RESTDAY,
                        permissionMissing = perm, scheduledAction = action
                    )
                )
            }
        }
    }

    @Test
    fun `arm decision - UNKNOWN fails open, delegates to scheduled action`() {
        // UNKNOWN（状态未知）必须 fail-open 照排，与上班侧对称
        assertEquals(
            ClockScheduler.ArmDecision.SCHEDULE,
            ClockScheduler.resolveArmClockOutDecision(
                clockOutEnabled = true, completedToday = false,
                status = LocalScheduleManager.WorkdayStatus.UNKNOWN,
                permissionMissing = false, scheduledAction = ClockScheduler.ClockAction.SCHEDULE
            )
        )
        assertEquals(
            ClockScheduler.ArmDecision.COMPENSATE,
            ClockScheduler.resolveArmClockOutDecision(
                clockOutEnabled = true, completedToday = false,
                status = LocalScheduleManager.WorkdayStatus.UNKNOWN,
                permissionMissing = false, scheduledAction = ClockScheduler.ClockAction.COMPENSATE
            )
        )
    }

    @Test
    fun `arm decision - permission missing returns NEXT_WORKDAY`() {
        // 权限缺失时，无论 scheduledAction 是什么，都必须 NEXT_WORKDAY
        for (action in ClockScheduler.ClockAction.values()) {
            assertEquals(
                "permMissing + action=$action → NEXT_WORKDAY",
                ClockScheduler.ArmDecision.NEXT_WORKDAY,
                ClockScheduler.resolveArmClockOutDecision(
                    clockOutEnabled = true, completedToday = false,
                    status = LocalScheduleManager.WorkdayStatus.WORKDAY,
                    permissionMissing = true, scheduledAction = action
                )
            )
        }
    }

    @Test
    fun `arm decision - all clear delegates to scheduled action`() {
        // 所有短路均通过 + 权限正常：透传 scheduledAction
        assertEquals(
            ClockScheduler.ArmDecision.SCHEDULE,
            ClockScheduler.resolveArmClockOutDecision(
                clockOutEnabled = true, completedToday = false,
                status = LocalScheduleManager.WorkdayStatus.WORKDAY,
                permissionMissing = false, scheduledAction = ClockScheduler.ClockAction.SCHEDULE
            )
        )
        assertEquals(
            ClockScheduler.ArmDecision.COMPENSATE,
            ClockScheduler.resolveArmClockOutDecision(
                clockOutEnabled = true, completedToday = false,
                status = LocalScheduleManager.WorkdayStatus.WORKDAY,
                permissionMissing = false, scheduledAction = ClockScheduler.ClockAction.COMPENSATE
            )
        )
        assertEquals(
            ClockScheduler.ArmDecision.SKIP,
            ClockScheduler.resolveArmClockOutDecision(
                clockOutEnabled = true, completedToday = false,
                status = LocalScheduleManager.WorkdayStatus.WORKDAY,
                permissionMissing = false, scheduledAction = ClockScheduler.ClockAction.SKIP
            )
        )
    }

    // ====================================================================================
    // resolveClockOutToastKey 真值表（Critical 1 五轮：挡住 Toast 文案与实际状态相反回归）
    // ====================================================================================

    @Test
    fun `toast key - OFF switch always returns OFF regardless of workday and decision`() {
        // 关键回归：ON→OFF 取消分支后 decision=null，绝不能弹「已开启…下一工作日生效」
        for (isWorkday in booleanArrayOf(true, false)) {
            for (decision in listOf(null, ClockScheduler.ArmDecision.SCHEDULE, ClockScheduler.ArmDecision.SKIP, ClockScheduler.ArmDecision.NEXT_WORKDAY, ClockScheduler.ArmDecision.DISABLED)) {
                assertEquals(
                    "newState=false, isWorkday=$isWorkday, decision=$decision",
                    ClockScheduler.ClockOutToastKey.OFF,
                    ClockScheduler.resolveClockOutToastKey(false, isWorkday, decision)
                )
            }
        }
    }

    @Test
    fun `toast key - RESTDAY ON always returns ON_REST regardless of decision`() {
        for (decision in listOf(null, ClockScheduler.ArmDecision.SCHEDULE, ClockScheduler.ArmDecision.NEXT_WORKDAY, ClockScheduler.ArmDecision.SKIP)) {
            assertEquals(
                "newState=true, isWorkday=false, decision=$decision",
                ClockScheduler.ClockOutToastKey.ON_REST,
                ClockScheduler.resolveClockOutToastKey(true, false, decision)
            )
        }
    }

    @Test
    fun `toast key - WORKDAY ON with SCHEDULE returns ON_WORKDAY_SCHEDULE`() {
        assertEquals(
            ClockScheduler.ClockOutToastKey.ON_WORKDAY_SCHEDULE,
            ClockScheduler.resolveClockOutToastKey(true, true, ClockScheduler.ArmDecision.SCHEDULE)
        )
    }

    @Test
    fun `toast key - WORKDAY ON with non-SCHEDULE returns ON_WORKDAY_PASSED`() {
        assertEquals(
            ClockScheduler.ClockOutToastKey.ON_WORKDAY_PASSED,
            ClockScheduler.resolveClockOutToastKey(true, true, ClockScheduler.ArmDecision.NEXT_WORKDAY)
        )
        assertEquals(
            ClockScheduler.ClockOutToastKey.ON_WORKDAY_PASSED,
            ClockScheduler.resolveClockOutToastKey(true, true, ClockScheduler.ArmDecision.SKIP)
        )
        assertEquals(
            ClockScheduler.ClockOutToastKey.ON_WORKDAY_PASSED,
            ClockScheduler.resolveClockOutToastKey(true, true, ClockScheduler.ArmDecision.COMPENSATE)
        )
        // decision=null（ON→OFF 未跃迁场景，理论上不会到此处，但兆底返回 PASSED）
        assertEquals(
            ClockScheduler.ClockOutToastKey.ON_WORKDAY_PASSED,
            ClockScheduler.resolveClockOutToastKey(true, true, null)
        )
    }

    // ====================================================================================
    // clockOutRecoveryScope 与 fullFallbackScope 不变量（S#7 五轮：锁死下班补排 includeClockIn 恒 false）
    // ====================================================================================

    @Test
    fun `clock out recovery scope - includeClockIn always false`() {
        val (includeClockIn, includeClockOut) = ClockScheduler.clockOutRecoveryScope()
        assertFalse("下班补排 includeClockIn 必须为 false（锁死 Warning 3）", includeClockIn)
        assertTrue("下班补排 includeClockOut 必须为 true", includeClockOut)
    }

    @Test
    fun `full fallback scope - clock out enabled returns BOTH`() {
        val scope = ClockScheduler.fullFallbackScope(true)
        assertEquals(ClockScheduler.FallbackScope.BOTH, scope)
    }

    @Test
    fun `full fallback scope - clock out disabled returns CLOCK_IN_ONLY`() {
        val scope = ClockScheduler.fullFallbackScope(false)
        assertEquals(ClockScheduler.FallbackScope.CLOCK_IN_ONLY, scope)
        assertFalse(scope.includeClockOut)
    }
}
