/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.os.BatteryManager

/**
 * 「是否在充电 / 怎么供电」的多级降级决策层。
 *
 * 这里是**纯函数**：不含 I/O、不碰 `Context`、不读 sysfs，只把每一级已经拿到的值排一次序。
 * 把它单独拆出来有两个目的：
 *  1. 降级顺序变成可断言的对象（`BatteryManagerBridge` 只负责“取”，不负责“挑”）；
 *  2. 它能在普通 JVM 上直接跑，本机（Windows，没有 `/sys`）也能真的验证顺序，
 *     而不是只对着源码做静态断言。
 *
 * 常量取自 [BatteryManager] 的编译期常量（kotlinc 会内联成字面量），所以本文件在 JVM 上
 * 运行时不加载任何 android 类。
 *
 * 顺序的由来（每一级都有明确理由，见 `BatteryManagerBridge` 的类注释）：
 *  1. `ACTION_BATTERY_CHANGED` sticky 广播 —— 语义最准，但**只在 App 进程可用**；
 *  2. `getIntProperty(BATTERY_PROPERTY_STATUS)` —— 纯 binder，**特权进程里也活**；
 *     平台没有对应的「供电方式」property，所以这一级只有充电状态；
 *  3. `/sys/class/power_supply` —— 唯一能给出供电方式（AC/USB/无线/底座）的非广播来源；
 *  4. 最近一次已知值（带过期时间）—— 前三层全灭时的兜底，且**必须标记为可能过期**。
 *
 * **绝不回落到 `BatteryManager.isCharging()`**：它只反映本进程收到的最后一条电量广播，
 * 特权进程一条都收不到，恒 `false`——原始缺陷正是这个回落。
 *
 * @author xjunz 2026/12/12
 */

/** 已采用的取值来自哪一级；`NONE` = 四级全灭。 */
internal enum class BatterySource(val label: String) {
    BROADCAST("sticky-broadcast"),
    BINDER("battery-property"),
    SYSFS("sysfs"),
    CACHE("cache"),
    NONE("none"),
}

/** 一次「是否在充电」判定的结果：值 + 来历。 */
internal data class ChargingDecision(val value: Boolean?, val source: BatterySource)

/** 一次「供电方式」判定的结果：位掩码 + 来历。 */
internal data class PluggedDecision(val value: Int?, val source: BatterySource)

internal object BatterySourceDecision {

    /**
     * 缓存有效窗口：只有在这个年龄内，第 4 级才允许回答。
     *
     * 故意短——充电状态是用户期望「现在的」状态，缓存只该跨过一次短暂的读取失败，
     * 不该把几小时前的状态当现在报出去。
     */
    const val CACHE_TTL_MILLS = 2 * 60 * 1000L

    /** 平台 `BATTERY_STATUS_*` 里哪些算「正在充电」。`FULL` 也算（插着电，只是不涨了）。 */
    private fun statusToCharging(status: Int): Boolean? = when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING,
        BatteryManager.BATTERY_STATUS_FULL -> true

        BatteryManager.BATTERY_STATUS_DISCHARGING,
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false

        else -> null
    }

    /** 缓存是否还能用。`null` 年龄 = 从来没有缓存过。 */
    private fun cacheUsable(ageMills: Long?): Boolean {
        return ageMills != null && ageMills in 0..CACHE_TTL_MILLS
    }

    /**
     * 充电状态：广播 → binder property → sysfs → 缓存。
     *
     * @param broadcastStatus sticky 广播里的 `EXTRA_STATUS`，`null`/`UNKNOWN` = 这一级没读到。
     * @param binderStatus `getIntProperty(BATTERY_PROPERTY_STATUS)`，同样 `null` = 没读到。
     * @param sysfs [PowerSupplySysfs] 的结论。
     * @param cached 最近一次由第 1..3 级测到的值。
     * @param cachedAgeMills 该值距今多少毫秒；`null` = 没有缓存。过期的缓存**不参与**判定，
     *   否则就是把未知说成已知。
     */
    fun charging(
        broadcastStatus: Int?,
        binderStatus: Int?,
        sysfs: Boolean?,
        cached: Boolean?,
        cachedAgeMills: Long?,
    ): ChargingDecision {
        broadcastStatus?.let { status ->
            statusToCharging(status)?.let { return ChargingDecision(it, BatterySource.BROADCAST) }
        }
        binderStatus?.let { status ->
            statusToCharging(status)?.let { return ChargingDecision(it, BatterySource.BINDER) }
        }
        sysfs?.let { return ChargingDecision(it, BatterySource.SYSFS) }
        if (cached != null && cacheUsable(cachedAgeMills)) {
            return ChargingDecision(cached, BatterySource.CACHE)
        }
        return ChargingDecision(null, BatterySource.NONE)
    }

    /**
     * 供电方式：广播 → sysfs → 缓存。
     *
     * 中间没有 binder 一级：平台上**不存在**「供电方式」的 `BATTERY_PROPERTY_*`
     * （`STATUS`/`CAPACITY`/`CHARGE_COUNTER`/`CURRENT_*`/`ENERGY_COUNTER` 都不是位掩码），
     * 所以 `EXTRA_PLUGGED` 的唯一非广播来源就是 sysfs。结果里的 `0` 只能由
     * 「确实读到了、确实没插电」产生，**不能由「读不到」冒充**。
     *
     * @param broadcastPlugged 广播里的 `EXTRA_PLUGGED`；`0` 是合法值（确实没插电），
     *   只有 `null`（广播没读到）才跳过这一级。
     * @param sysfsPlugged sysfs 读到的位掩码；`null` = 没读到任何供电口，跳级。
     */
    fun plugged(
        broadcastPlugged: Int?,
        sysfsPlugged: Int?,
        cached: Int?,
        cachedAgeMills: Long?,
    ): PluggedDecision {
        if (broadcastPlugged != null) {
            return PluggedDecision(broadcastPlugged, BatterySource.BROADCAST)
        }
        sysfsPlugged?.let { return PluggedDecision(it, BatterySource.SYSFS) }
        if (cached != null && cacheUsable(cachedAgeMills)) {
            return PluggedDecision(cached, BatterySource.CACHE)
        }
        return PluggedDecision(null, BatterySource.NONE)
    }
}
