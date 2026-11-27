我想做一个APP，运行在andriod上，主要作用就是自动打卡飞书上的上下班。你帮我写一个需求文档。

把项目需求文档写到docs/prd.md文档中

对于测试3：
更正一下，对于我的飞书要依赖于文本匹配（匹配“假勤”、“打卡”、“上班打卡”、“下班打卡”）
另外，我把假勤也做成了桌面快捷图标，可以从桌面快捷图标直接进入打卡

1.对/docs/bugs/code_review_report.md文档中提出的问题进行修正
2.上班时间范围改为7:30到8:20

对于测试3：
1.提示没找到假勤
2.能找到飞书，并打卡
上面两个桌面上都有


还是没找到假勤，算了不找假勤。另外我的飞书开启了极速打卡，只要启动飞书就自动打卡，所以我不知道程序有没有帮我打书。

现在界面的文案需要修改吗？

每次安装APK时，都不能覆盖安装，必须卸载以前安装过的，才能进行新的安装

每次新安装APK后，都要重新设置权限，而且设置悬浮窗权限时特别麻烦，有什么简便的方法

应用的名称从LarkAutoClock改为autoDO

生成十个极简且抽象的图标放在docs/imgs下，我来选一个中意的
选icon_4做为我的应用图标

如何进行自动打卡测试，由于上班卡我已手动打卡了，不能再次打卡，那我如何进行测试呢

对程序6个项目的文字排版，现在都是居中对齐，不美观，如何排版才最美观。

打卡历史记录和配置打卡时间的弹窗能美观点吗

检查有没有闪退的情况

C:/Users/ch086833/.gemini/antigravity-cli/brain/8bf1ae8d-86d7-43ed-9f22-77769991674e/code_review_report.md，查看这个报告，修正报告中提出的问题。

现在我们的无障碍服务只有在飞书处于前台时才会被唤醒工作
上面什么意思，飞书没启动，那不是不能自动打卡了？

C:/Users/ch086833/.gemini/antigravity-cli/brain/8bf1ae8d-86d7-43ed-9f22-77769991674e/code_review_report.md，查看这个报告，审核报告中提出的问题有没有很好的解决。

C:/Users/ch086833/.gemini/antigravity-cli/brain/8bf1ae8d-86d7-43ed-9f22-77769991674e/accessibility_service_deep_dive.md，这个报告提出的问题真的存在吗？
C:/Users/ch086833/.gemini/antigravity-cli/brain/8bf1ae8d-86d7-43ed-9f22-77769991674e/wake_and_dismiss_keyguard_deep_dive.md，这个报告提出的问题真的存在吗？
C:/Users/ch086833/.gemini/antigravity-cli/brain/8bf1ae8d-86d7-43ed-9f22-77769991674e/alarm_and_holiday_scheduler_deep_dive.md，这个报告提出的问题真的存在吗？

未能运行编译/测试，在不安装Android Studio情况下，能解决吗

经过这二天的测试，自动打卡正常，是不是可以做为正式1.0版了，如何用git标注为正式版

经过这几天的测试，发现二个问题：
1.11号周六，为我自动打卡了
2.13号周一，上班卡没有打

根据上面的建议，我们来一个一个的解决。

每次打卡后，会有系统信息提示，我只需要记录在日志中，不需要信息提示通知。

清除项目中无用的代码和资源

我现在最担心的是周五的下班卡和周一的上班卡。你要对这两次卡执行最严格的测试。

github ci的测试结果在哪能看到

发现 1：打卡周期选择功能缺失（用户无法选择周一至周五等周期）
代码位置：app/src/main/java/com/lark/autoclock/MainActivity.kt（showTimeConfigDialog() 第 298-381 行）；app/src/main/res/layout/dialog_time_config.xml（全文）
问题描述：PRD 3.1.1 要求"用户可选择打卡周期（默认周一至周五）"。当前的时间配置弹窗（dialog_time_config.xml）只有上班/下班的"开始-结束"四个时间点，没有任何打卡周期（星期几）的选择 UI。周期判定完全依赖节假日 API + 本地 resolveStatusOnNetworkFailure（硬编码周六周日为休息），用户无法自定义打卡周期（例如改为周日至周四、或包含周六）。
修复建议：在配置弹窗中增加一周七天多选（默认勾选周一至周五），将结果存入 SharedPreferences；DailySetupReceiver 和 ClockScheduler 在 API 失败回退时读取用户配置的周期而非硬编码 Mon-Fri。
发现 2：节假日 API 查询时机与 PRD 不符
代码位置：app/src/main/java/com/lark/autoclock/scheduler/DailySetupReceiver.kt 第 22-23 行、第 31 行；ClockScheduler.scheduleDailySetup() 第 79-84 行（固定 00:30）
问题描述：PRD 3.1.2 明确要求"App 每天在打卡任务前 30 分钟联网请求节假日接口"。当前实现在凌晨 00:30 的 DailySetupReceiver 中一次性查询节假日并决定当天是否排打卡闹钟。虽然时间上确实在打卡任务之前，但并非"打卡任务前 30 分钟"，而是提前数小时。若 00:30 时网络正常但打卡前网络波动，当天判定结果无法修正（例如临时公布的节假日变动）。
修复建议：在每次打卡闹钟触发时（ClockActionReceiver）再次执行一次节假日查询（距打卡约 30 分钟内的兜底校验），或调整查询时机使其更贴近"打卡前 30 分钟"。当前方案可作为预查询保留，但应补一次临近校验。

上面两个问题，如何解决？显示月历，手动选择打卡日期？

放弃节假日 API，完全依赖用户手动在月历上设置的日期来进行打卡。这样程序逻辑简单，实现容易，是不是更好。

根据上面的代码修改，更新PRD.md


发现 3：模拟滑动解锁未实现（仅用 KeyguardManager API）
代码位置：app/src/main/java/com/lark/autoclock/WakeActivity.kt 第 26-52 行；app/src/main/res/xml/accessibility_service_config.xml 第 8 行（canPerformGestures="true" 但未使用）
问题描述：PRD 3.1.3 要求"模拟向上一划解除滑动锁"，PRD 2 节也明确"在备用机处于'免密/仅滑动解锁'状态下模拟向上滑动动作进行解锁"。当前 WakeActivity 仅通过 KeyguardManager.requestDismissKeyguard() 和 WindowManager Flags 来消除锁屏，没有任何模拟上滑手势（dispatchGesture）代码。无障碍配置虽声明了 canPerformGestures="true"，但服务中从未调用过手势分发。
修复建议：在解锁阶段对滑动锁屏使用 AccessibilityService.dispatchGesture() 模拟从屏幕底部向上的滑动轨迹（带随机起止点），以符合 PRD 的"模拟人工滑屏解锁"要求，同时增强对部分仅认手势的国产 ROM 的兼容性。

模拟向上一划解除滑动锁这个需求有什么作用，我只要求能帮我打卡就行

发现 4：飞书进程未强行关闭，未实现"冷启动"
代码位置：app/src/main/java/com/lark/autoclock/service/AutoClockAccessibilityService.kt 第 81-100 行（launchFeishu()）
问题描述：PRD 3.1.3 明确要求"强行关闭已经在后台运行的飞书进程，重新冷启动飞书，确保每次启动后进入的都是飞书初始首页"。当前 launchFeishu() 仅调用 packageManager.getLaunchIntentForPackage() + startActivity()，没有任何强制结束飞书进程的逻辑（无 ActivityManager.killBackgroundProcesses 或 forceStopPackage）。这意味着如果飞书已在后台运行，拉起的是热启动，可能停留在上次页面而非初始首页，直接破坏后续导航的可靠性。
修复建议：在启动飞书前，通过 ActivityManager 结束飞书进程（注：普通应用无 forceStopPackage 权限，可借助无障碍服务的 performGlobalAction 或辅助手段清理后台），或改用无障碍点击"最近任务→清除全部"等方式确保冷启动进入首页。

和发现 3一样，为什么要冷启动

发现 6：工作台导航、打卡子应用点击完全缺失
代码位置：app/src/main/java/com/lark/autoclock/service/AutoClockAccessibilityService.kt 第 50-134 行（onStartCommand 与 onAccessibilityEvent）
问题描述：PRD 3.1.3 路径导航步骤 1-2 要求：① 等待主页加载，无障碍识别并点击底部"工作台"；② 在工作台中查找名为"打卡"的子应用并点击进入。当前 AutoClockAccessibilityService 采用"极速打卡模式"——启动飞书后仅监听无障碍事件、扫描全屏文字中是否出现"打卡成功"，完全没有：查找"工作台"节点并 performAction(ACTION_CLICK) 的逻辑、查找"打卡"子应用并点击的逻辑。整个 UI 导航链路缺失，打卡是否成功完全依赖飞书自身是否在启动后自动跳转打卡页（极不可靠）。
修复建议：实现基于 findAccessibilityNodeInfosByText("工作台") 的节点查找与点击，再逐步查找"打卡"应用入口并点击，每步增加节点轮询与超时重试，形成状态机驱动的导航流程。

解实当前是通过极速打卡方式来自动打卡的，还需要再象prd.md中弄的那么复杂吗？

发现 7：上班/下班打卡类型未区分
代码位置：app/src/main/java/com/lark/autoclock/scheduler/ClockScheduler.kt 第 149-175 行；app/src/main/java/com/lark/autoclock/scheduler/ClockActionReceiver.kt 第 54-57 行
问题描述：PRD 3.1.3 步骤 3 要求"识别当前打卡类型（上班/下班）"。ClockScheduler 虽用不同 requestCode（1001=上班、1002=下班）注册闹钟，但两个 PendingIntent 的 Intent 没有任何 extra 区分上班/下班。ClockActionReceiver.onReceive 第 56 行始终 putExtra("CHAIN_ACTION", "ACTION_START_CLOCK_IN")，将上班和下班统一当作"上班打卡"处理。系统无法知道当前是上班还是下班打卡，自然也无法执行"识别打卡类型"的步骤。
修复建议：在闹钟 Intent 中携带 EXTRA_CLOCK_TYPE（CLOCK_IN / CLOCK_OUT），ClockActionReceiver 透传给 WakeActivity 与 AccessibilityService，由服务根据类型在打卡页选择对应按钮。

这个问题真实存在吗？要修正吗？

帮我修正这个问题

在ui和系统文案方面有什么要改进的

按上面你的建议进行优化


基础打卡周期，这里UI让人看不懂，仅有一些多选框

在ui和系统文案方面有什么要改进的。现在ui中的一些黑底灰字，让人根本看不清楚。

今天下班打卡，日志中记录了未确认，极速打卡应已触发，可实际上没有打卡成功。是什么原因？

补充一点，打卡应用是飞书里面的假勤
通常只要打开飞书，就会自动极速打卡

平时极速打卡成功会报如下：
下班极速打卡成功
打卡时间：17:39
打卡地址：维达智谷打卡点

打卡周期设置中，用来设置的7个数字一行显示不下，已经无法看到周一和周日

有时应用正常运行了一段时间，无障碍会失效，造成无法打卡，如何解决

adb shell pm grant com.lark.autoclock android.permission.WRITE_SECURE_SETTINGS总是执行不成功，我要换台电脑试试，把操作步骤写成文档，放到docs目录下，方便我执行。

又出现了周五下班卡和周一上班卡没有打的情况，这两次卡是我最重要的卡，为什么没有打，而且这次无障碍没有报失效。并且在没打卡后，我进行模拟解锁是成功的。



我的手机是realme大师探索版,把手机型号写入相关的项目文档中。

1.昨天下班卡也没打，我发现无障碍失效，应用没有提示失效
2.手机拿回家，连家里电脑成功的执行了adb shell pm grant com.lark.autoclock android.permission.WRITE_SECURE_SETTINGS
下一步我应该做什么

1.手机应用如何查看有WRITE_SECURE_SETTINGS权限
2.手机应用卸载后，更新的了应用并重新编译为apk，重装应用时，应用还有WRITE_SECURE_SETTINGS权限吗？

现在解决了无障碍失效导致不打卡的情况了吗？

从github上下载编译好的apk，在手机重新安装，报
安装失败 已安装了签名冲突的应用 
我要的是可以覆盖安装，避免以前给的权限失效

如图所示打卡日志，又出现周一无法打卡，无障碍失效的情况，如何解决？


打卡日志的文字不能复制


为了解决 安装失败 已安装了签名冲突的应用 问题，我需要github重编译APK，我好在手机进行测试有没有解决，如何做？

不改代码只给建议，检查当前应用的UI有哪些可改进的？


宽度不够，不能完整显示一周7天

[2026-09-11 08:10:27] [上班] ⚠️未确认 - 飞书已启动，极速打卡应已触发（未检测到明确确认文字）

[2026-09-10 17:10:56] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-10 08:02:59] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

[2026-09-09 17:09:15] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-09 07:34:33] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

[2026-09-08 17:05:13] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-08 08:21:28] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

[2026-09-07 17:10:10] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-07 07:53:33] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

[2026-09-04 17:03:58] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-04 07:58:15] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

[2026-09-03 17:21:29] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-02 17:10:57] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-02 08:14:32] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

打卡记录如上，今天上班卡没有打，是什么原因？不要动代码。

对于这种漏打没有什么好的解决办法吗


资产大盘页增加一个导出查询结果的功能

[2026-09-11 17:00:22] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-11 08:10:27] [上班] ⚠️未确认 - 飞书已启动，极速打卡应已触发（未检测到明确确认文字）

[2026-09-10 17:10:56] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

[2026-09-10 08:02:59] [上班] ✅已确认 - 极速打卡成功！检测到: 上班极速打卡成功

[2026-09-09 17:09:15] [下班] ✅已确认 - 极速打卡成功！检测到: 下班极速打卡成功

最新打卡记录如上，今天2026-09-14的上班卡没打，什么原因？ 为什么不能象系统应用闹钟一样，每天都能准时响闹钟？ 如何优化代码做到不漏打？


















