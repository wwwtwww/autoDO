package com.lark.autoclock.scheduler

import com.lark.autoclock.Constants
import com.lark.autoclock.utils.ClockOutTransitionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下班打卡独立开关对「滚动保底覆盖范围」决策的纯函数单元测试（无 Robolectric，纯 JVM）。
 *
 * 覆盖 ClockScheduler.resolveRollingFallbackScope 新增的 clockOutEnabled 重载：
 * 1. 关闭下班时，下班卡闭环也只补下一工作日上班保底（复用 CLOCK_IN_ONLY，includeClockOut=false）
 * 2. 开启下班时，下班卡闭环恢复上班+下班双保底（BOTH，回归保护）
 * 3. 锁死「上班闭环不得覆盖今天 1002 下班闹钟」不变量：无论开关如何，上班卡恒返回 CLOCK_IN_ONLY
 * 4. 非法 clockType（测试卡 / 未知）→ null，不布防
 * 5. 原单参重载向后兼容：默认视为下班已启用
 */
class ClockOutPolicyTest {

    // ====================================================================================
    // 双参重载：clockOutEnabled 参与决策
    // ====================================================================================

    @Test
    fun `fallback scope - clock out with clockout disabled - only clock in`() {
        // 下班已停用：下班卡闭环也只需补下一工作日上班保底，绝不能排下班
        val scope = ClockScheduler.resolveRollingFallbackScope(
            Constants.CLOCK_TYPE_CLOCK_OUT,
            clockOutEnabled = false
        )
        assertEquals(ClockScheduler.FallbackScope.CLOCK_IN_ONLY, scope)
        assertTrue(scope!!.includeClockIn)
        assertFalse(scope.includeClockOut)
    }

    @Test
    fun `fallback scope - clock out with clockout enabled - covers both`() {
        // 下班启用（回归保护）：下班卡闭环后今天两个闹钟均已触发，可安全补下一工作日上班+下班
        val scope = ClockScheduler.resolveRollingFallbackScope(
            Constants.CLOCK_TYPE_CLOCK_OUT,
            clockOutEnabled = true
        )
        assertEquals(ClockScheduler.FallbackScope.BOTH, scope)
        assertTrue(scope!!.includeClockIn)
        assertTrue(scope.includeClockOut)
    }

    @Test
    fun `fallback scope - clock in with clockout enabled - only clock in`() {
        // 关键不变量：上班卡闭环时 includeClockOut 必须为 false（今天 1002 尚未触发，不能被覆盖）
        val scope = ClockScheduler.resolveRollingFallbackScope(
            Constants.CLOCK_TYPE_CLOCK_IN,
            clockOutEnabled = true
        )
        assertEquals(ClockScheduler.FallbackScope.CLOCK_IN_ONLY, scope)
        assertTrue(scope!!.includeClockIn)
        assertFalse(scope.includeClockOut)
    }

    @Test
    fun `fallback scope - clock in with clockout disabled - only clock in`() {
        // 无论下班开关状态如何，上班闭环恒为 CLOCK_IN_ONLY，锁死不变量
        val scope = ClockScheduler.resolveRollingFallbackScope(
            Constants.CLOCK_TYPE_CLOCK_IN,
            clockOutEnabled = false
        )
        assertEquals(ClockScheduler.FallbackScope.CLOCK_IN_ONLY, scope)
        assertTrue(scope!!.includeClockIn)
        assertFalse(scope.includeClockOut)
    }

    // ====================================================================================
    // 非法 clockType：不布防
    // ====================================================================================

    @Test
    fun `fallback scope - test type - returns null regardless of switch`() {
        assertNull(ClockScheduler.resolveRollingFallbackScope("测试", clockOutEnabled = true))
        assertNull(ClockScheduler.resolveRollingFallbackScope("测试", clockOutEnabled = false))
    }

    @Test
    fun `fallback scope - unknown type - returns null regardless of switch`() {
        assertNull(ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_UNKNOWN, clockOutEnabled = true))
        assertNull(ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_UNKNOWN, clockOutEnabled = false))
    }

    // ====================================================================================
    // 单参重载：向后兼容（保护 SchedulerRobustnessTest 既有 4 个用例）
    // ====================================================================================

    @Test
    fun `fallback scope - legacy single arg clock out - defaults to both`() {
        // 原单参签名必须继续返回 BOTH，等价于 clockOutEnabled=true
        val scope = ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_CLOCK_OUT)
        assertEquals(ClockScheduler.FallbackScope.BOTH, scope)
        assertTrue(scope!!.includeClockOut)
    }

    @Test
    fun `fallback scope - legacy single arg clock in - still only clock in`() {
        val scope = ClockScheduler.resolveRollingFallbackScope(Constants.CLOCK_TYPE_CLOCK_IN)
        assertEquals(ClockScheduler.FallbackScope.CLOCK_IN_ONLY, scope)
        assertFalse(scope!!.includeClockOut)
    }

    // ====================================================================================
    // resolveClockOutAlarmPolicy：「是否下发 1002」最终判定的纯函数真值表（W6）
    // ====================================================================================

    @Test
    fun `clock out policy - disabled - always SKIP regardless of completion and scheduled action`() {
        // 关闭开关：无论今天是否已完成、随机时刻算出何动作，都必须 SKIP（不下发 1002、不补偿）
        for (completed in booleanArrayOf(true, false)) {
            for (action in ClockScheduler.ClockAction.values()) {
                assertEquals(
                    "clockOutEnabled=false, completed=$completed, scheduled=$action 应强制 SKIP",
                    ClockScheduler.ClockAction.SKIP,
                    ClockScheduler.resolveClockOutAlarmPolicy(
                        clockOutEnabled = false,
                        isCompletedToday = completed,
                        scheduledAction = action
                    )
                )
            }
        }
    }

    @Test
    fun `clock out policy - enabled but completed today - SKIP`() {
        // 启用但今天已确认完成：防重复打卡，即使算出 SCHEDULE/COMPENSATE 也应 SKIP
        assertEquals(
            ClockScheduler.ClockAction.SKIP,
            ClockScheduler.resolveClockOutAlarmPolicy(
                clockOutEnabled = true,
                isCompletedToday = true,
                scheduledAction = ClockScheduler.ClockAction.SCHEDULE
            )
        )
        assertEquals(
            ClockScheduler.ClockAction.SKIP,
            ClockScheduler.resolveClockOutAlarmPolicy(
                clockOutEnabled = true,
                isCompletedToday = true,
                scheduledAction = ClockScheduler.ClockAction.COMPENSATE
            )
        )
    }

    @Test
    fun `clock out policy - enabled and not completed - delegates to scheduled action`() {
        // 启用且未完成：直接透传基于随机时刻算出的 scheduledAction
        for (action in ClockScheduler.ClockAction.values()) {
            assertEquals(
                "enabled+未完成时应透传 scheduledAction=$action",
                action,
                ClockScheduler.resolveClockOutAlarmPolicy(
                    clockOutEnabled = true,
                    isCompletedToday = false,
                    scheduledAction = action
                )
            )
        }
    }

    // ====================================================================================
    // Suggestion #10 / Critical #1 契约测试：UI 层跃迁判定纯函数
    // ====================================================================================
    // 背景：弹窗保存路径一旦将 cancelClockOutAlarms 直接绑到最终 newState=false，
    //   “原本 OFF + 仅改时段 + 保存”就会抹掉已预排的下一工作日 1002。
    //   同理，无跃迁 schedule 会重抽下一工作日 1001。
    //   MainActivity 与弹窗保存均已重构为先读旧值快照、再走 ClockOutTransitionPolicy，
    //   仅当 shouldCancelOnTransition(was, now)=true 时才执行撤销。
    // ====================================================================================

    /**
     * 四种跃迁组合的完整枚举：仅 (was=true, now=false) 即 ON→OFF 应当 cancel。
     * 使用显式列表断言不依赖 JUnit4 Parameterized runner，保持与现有测试风格一致（纯 JVM）。
     */
    @Test
    fun `transition policy - cancel only on ON to OFF real transition`() {
        data class Case(val was: Boolean, val now: Boolean, val expectCancel: Boolean, val tag: String)
        val cases = listOf(
            Case(was = false, now = false, expectCancel = false, tag = "无变更：保持关闭→不能 cancel"),
            Case(was = true, now = true, expectCancel = false, tag = "无变更：保持开启→不能 cancel"),
            Case(was = true, now = false, expectCancel = true, tag = "ON→OFF 跃迁→必须 cancel"),
            Case(was = false, now = true, expectCancel = false, tag = "OFF→ON 跃迁→走重排分支，不能 cancel"),
        )
        for (c in cases) {
            assertEquals(
                "${c.tag} (was=${c.was}, now=${c.now})",
                c.expectCancel,
                ClockOutTransitionPolicy.shouldCancelOnTransition(c.was, c.now),
            )
        }
    }

    /**
     * schedule 分支与 cancel 分支互斥：四种组合中仅 (false,true) 即 OFF→ON 应触发重排。
     * 同时断言任一组合下 cancel 与 schedule 不会同时为 true，避免主开关处理双分支时“拆拆建建”。
     */
    @Test
    fun `transition policy - schedule only on OFF to ON and mutually exclusive with cancel`() {
        data class Case(val was: Boolean, val now: Boolean, val expectSchedule: Boolean, val tag: String)
        val cases = listOf(
            Case(was = false, now = false, expectSchedule = false, tag = "无变更：保持关闭→不重排"),
            Case(was = true, now = true, expectSchedule = false, tag = "无变更：保持开启→不重排"),
            Case(was = true, now = false, expectSchedule = false, tag = "ON→OFF→走 cancel 分支，不重排"),
            Case(was = false, now = true, expectSchedule = true, tag = "OFF→ON 跃迁→必须重排"),
        )
        for (c in cases) {
            val schedule = ClockOutTransitionPolicy.shouldScheduleOnTransition(c.was, c.now)
            val cancel = ClockOutTransitionPolicy.shouldCancelOnTransition(c.was, c.now)
            assertEquals("${c.tag} (was=${c.was}, now=${c.now})", c.expectSchedule, schedule)
            // 同一跃迁不可能既 cancel 又 schedule，避免主开关同时拆旧建新产生竞态
            assertFalse(
                "schedule 与 cancel 必须互斥 (was=${c.was}, now=${c.now})",
                schedule && cancel,
            )
        }
    }
}
