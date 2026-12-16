/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.bridge.BluetoothLinkQuery
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.event.BluetoothConnectionCache

/**
 * 「已连接蓝牙设备」/「未连接蓝牙设备」—— 极性感知的三态判据。
 *
 * ## 为什么必须单独一个类（不能再用 `booleanCriterion { ... }`）
 *
 * `booleanCriterion` 的 checker 只能返回 `Boolean`，**无法表达第三个状态**。
 * 用户 2026-12-12 的真机证据说明这正是 2.2 的病理：特权进程里蓝牙查询全部失败，
 * 被降级成空集合，于是「已连接」恒 false；而这个条件**是可反相的**，所以
 * 「未连接」恒 **true** —— 一个「时间变化时 → 如果 未连接蓝牙设备 → 延时3秒 → 震动」
 * 的任务因此每秒都在震动，而状态栏的蓝牙图标明明是连着的。
 *
 * 照 [KeyguardLockedCriterion] 的先例（「读不到时，无论是否取反都判不成立」）：
 * 查询 UNKNOWN 且缓存也空时**两个极性都返回 false**。代价是这类设备上
 * 「未连接蓝牙设备」永远不成立；收益是**不会因为读不到就谎称确认没连而误触发**。
 *
 * ## 与引擎反相的关系（这段最容易写错，所以单独说明）
 *
 * `Criterion.apply` 在 `isInverted` 时把 raw success / failure **互换**：
 * ```
 * 不反相：最终 = raw 是否成功
 * 反相  ：最终 = !raw 是否成功
 * ```
 * [BluetoothConnectionCache.matchesAnyConnected] 已经返回「**这一极性下条件是否成立**」
 * 的最终答案，所以这里只需把它编码回能穿过引擎反相的原始形状：
 * `最终成立 <=> (raw 成功) XOR engineInverts`，即 `raw 成功 = 最终成立 XOR engineInverts`。
 *
 * @author xjunz 2024/12/12
 */
class BluetoothAnyConnectedCriterion : Criterion<Unit, Boolean>() {

    override fun getDefaultMatchValue(runtime: TaskRuntime): Boolean = true

    override suspend fun matchTarget(target: Unit, value: Boolean): AppletResult {
        // 「这条判据到底跑过没有」本身是要证明的结论（2026-12-13 的教训）：
        // 上一轮把新实现写进了**另一个注册表**，真机 trace.log 里
        // `BluetoothLinkQuery:` 命中 0 次 —— 而当时没有任何一行能证明
        // 「新判据被实例化过」。所以这里必须自报家门。
        //
        // 首条**立即**输出（`diagOnFirstUse` 内部只在第一次放行），
        // 之后按 BluetoothLinkQuery 的 60s 窗口节流，不会冲掉 3h 窗口。
        BluetoothLinkQuery.diagOnFirstUse("criterion-evaluated anyConnected isInverted=$isInverted")
        // value 是本判据「期望已连接」的配置值。本选项没有注册值参数，所以 value 恒为
        // getDefaultMatchValue() = true；这里仍然把它折进去，是为了万一将来有人给这个
        // 判据加一个「是/否」参数时不至于静默错位。
        // 「未连接」既可能来自引擎反相，也可能来自 value=false，两者是同一件事。
        //
        // ⚠ 运算符必须是 `==` 而不是 `!=`（2026-12-13 修）：上一轮写成了 `!=`，
        // 而 value 恒为 true，于是 `wantsNotConnected = false != true = **true**` ——
        // 「已连接蓝牙设备」实际去问的是「未连接成立吗」。结果是 100% 极性反转：
        //   已连接（connected）→ 返回 false；未连接（inverted）→ 返回 true。
        // 这正是用户真机截图里「蓝牙明明连着，任务却每秒都判未连接去震动」。
        // 推导四象限（value=true）：
        //   isInverted=F → wantsNotConnected=F → 问「已连接成立吗」→ 正确
        //   isInverted=T → wantsNotConnected=T → 问「未连接成立吗」→ 正确
        val wantsNotConnected = isInverted == value
        val holds = BluetoothConnectionCache.matchesAnyConnected(wantsNotConnected)
        // 编码回原始形状，让 Criterion.apply 的反相把结果还原成 holds。
        val wantRawSuccess = holds != isInverted
        return if (wantRawSuccess) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
    }
}
