package com.lark.autoclock.utils

/**
 * 下班打卡开关「状态跃迁」判定（无状态逻辑，抽成纯 object 便于 JVM 单测）。
 *
 * 背景与约束（Critical #1）：
 * - LocalScheduleManager.setClockOutEnabled 对相同值静默 early-return，不产生任何写入；
 *   若 UI 侧仅根据「最终 newState」决定是否撤销闹钟，就会把「原本 OFF + 仅改时段 + 保存」
 *   这种无跃迁的路径也当成关闭处理，抹掉已预排的下一工作日 1002。
 * - 撤销动作必须绑定真实状态跃迁（ON -> OFF），而不是最终状态本身。
 *
 * 同理，「重排 / 补排下一工作日 1002」也必须绑定 OFF -> ON 跃迁，避免无变更保存触发
 * 重复排班或覆盖今日已确认完成的闹钟。无跃迁 schedule 会重抽下一工作日 1001。
 *
 * S#9（五轮）更新：1002 下一工作日补排已由 armClockOutToday 经 scheduleNextWorkdayClockOutInAdvance
 * 内部自愈且不碰 1001；跃迁契约仍约束 cancel 与今日 1002 重排（主界面开关 + 弹窗保存两条路径）。
 */
object ClockOutTransitionPolicy {

    /**
     * 是否为 ON -> OFF 跃迁：仅当此前开启且现在关闭时，才需要撤销下班闹钟与重试链。
     */
    @JvmStatic
    fun shouldCancelOnTransition(wasEnabled: Boolean, nowEnabled: Boolean): Boolean =
        wasEnabled && !nowEnabled

    /**
     * 是否为 OFF -> ON 跃迁：仅当此前关闭且现在开启时，才需要触发今日 / 下一工作日重排。
     */
    @JvmStatic
    fun shouldScheduleOnTransition(wasEnabled: Boolean, nowEnabled: Boolean): Boolean =
        !wasEnabled && nowEnabled
}
