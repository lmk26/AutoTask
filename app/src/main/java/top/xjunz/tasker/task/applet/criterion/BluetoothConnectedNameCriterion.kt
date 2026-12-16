/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.event.BluetoothConnectionCache

/**
 * 「当前连接的蓝牙设备名称是」—— 当某台蓝牙设备（按名称**或 MAC**）当前处于连接
 * 状态时为真。极性感知的三态判据。
 *
 * ## 数据源
 *
 * 本判据过去只读 [BluetoothConnectionCache] 的广播缓存，而那份缓存在 Android 17 的
 * Shizuku 特权进程里几乎不会更新（收不到广播投递，manifest 静态接收器要经 binder 转发，
 * 转发断了就永久过期），于是表现成「断开重连才生效」。[BluetoothConnectionCache] 现在
 * 每次访问都先做主动系统查询、查询不到才回退广播缓存，本判据因此自动获得实时性，
 * **不需要再订阅任何广播、也不需要短周期兜底**——每次求值就是一次新鲜查询。
 *
 * ## 三态
 *
 * 与 [BluetoothAnyConnectedCriterion] 一样，这里也要区分「读过但没匹配上」和
 * 「根本读不到」。后者（查询 UNKNOWN 且缓存空）时两个极性都不成立，理由见那边。
 *
 * 另有一个只在本判据出现的状态：**连了某台设备，但说不出是哪台**
 * （profile 级状态确定连着，而代理还没就绪拿不到设备名）。这时「是 X」和「不是 X」
 * 都不能成立——说不出是谁，就不能断言不是 X。
 *
 * ## 泛型参数必须是 `Criterion<Unit, String>`，不能是 `Criterion<Unit, Boolean>`
 *
 * 2026-12-13 实测（`probe_cce2.kt`，真实 kotlinc 编译后执行）：
 * `Criterion` 的 `getMatchValue()` 把 `values.first()` 按 **V** 造型后再交给
 * `matchTarget(target, value)`。本选项注册的是 `withValueArgument<String>`，
 * 所以运行时传进来的是 `String`。若类声明成 `Criterion<Unit, Boolean>`，
 * 这个 String 会在**拆箱成 Boolean 的那一刻**抛 `ClassCastException`
 * （JVM 的 CHECKCAST java/lang/Boolean），任务在
 * `XTask: failure at ... reason=...` 处直接失败。
 *
 * 这不是理论风险：上一轮就是这么写的（`Criterion<Unit, Boolean>` + 在体内
 * `values.firstOrNull()` 取名字），只是当时没有真机日志证明它被执行到。
 * 无值参数的 [BluetoothAnyConnectedCriterion] 不受影响 —— 它走
 * `getDefaultMatchValue()`，不会碰 String。
 *
 * ## 匹配口径
 *
 * 匹配交给 `BluetoothLinkDecision.matchesNameCondition`，那里修掉了原实现的两处错误：
 * 名称用 `==` 比较（对端名字大小写不同就失配）、MAC 用小写去比大写集合（必然失配）。
 *
 * @author xjunz 2024/11/10
 */
class BluetoothConnectedNameCriterion : Criterion<Unit, String>() {

    override fun getDefaultMatchValue(runtime: TaskRuntime): String = ""

    override suspend fun matchTarget(target: Unit, value: String): AppletResult {
        // 与 BluetoothAnyConnectedCriterion 同理：必须自报家门，否则
        // 「这条判据到底有没有被求值」在导出的 trace.log 里无从判断。
        top.xjunz.tasker.bridge.BluetoothLinkQuery.diagOnFirstUse(
            "criterion-evaluated connectedName isInverted=$isInverted"
        )
        // 设备名就是**匹配值**（value），不是额外参数。取 values 与取 value 等价，
        // 但 value 是引擎已经反序列化好的那一份，直接用它。
        val wanted = value.trim().ifBlank { values.values.firstOrNull()?.toString()?.trim() }
        if (wanted.isNullOrBlank()) {
            // 没配置设备名：判据本身无意义，直接不成立（两个极性都不成立，
            // 与「未知」同样保守，不因为空格子就变成永远为真）。
            return if (isInverted) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
        }
        // 「不是 X」只来自引擎反相 —— 本判据的匹配值就是设备名，没有「是/否」布尔值。
        val holds = BluetoothConnectionCache.matchesConnectedName(
            target = wanted,
            isInverted = isInverted
        )
        // 同 BluetoothAnyConnectedCriterion：编码回能穿过 Criterion.apply 反相的原始形状。
        val wantRawSuccess = holds != isInverted
        return if (wantRawSuccess) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
    }
}
