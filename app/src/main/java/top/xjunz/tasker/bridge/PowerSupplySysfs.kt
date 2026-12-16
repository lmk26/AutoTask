/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import java.io.File

/**
 * 内核电源子系统（`/sys/class/power_supply`）的只读快照。
 *
 * 为什么需要它：`ACTION_BATTERY_CHANGED` 的「当前值」是一条 *sticky broadcast*，读它必须
 * `Context.registerReceiver`；而 Shizuku 特权进程（`shell`，uid 2000）注册接收器会抛
 * `SecurityException: Unable to find app for caller ...`（`_l2.txt:6636` 真机日志已证实）。
 * 平台自带的 `BatteryManager.isCharging()` 只反映「本进程收到的最后一条电量广播」，所以在那个
 * 进程里恒为 `false`。`getIntProperty(BATTERY_PROPERTY_STATUS)` 覆盖了「是否在充电」，但**没有**
 * 任何 `getIntProperty` 能给出「充电方式（AC/USB/无线/底座）」—— 这一个字段只能落到 sysfs。
 *
 * 本文件**刻意不 import 任何 `android.*`**，因此可以在普通 JVM 上（离线）用一棵假的电源目录树
 * 直接跑测试；[root] 就是为此留的注入点。内核 `power_supply` 类的 `type` / `online` /
 * `status` / `capacity` 文件是 uevent ABI 的一部分，Android 自己的 HealthService/charger 也读它们。
 *
 * @author xjunz 2026/12/12
 */
internal object PowerSupplySysfs {

    /** Android 标准路径；`/sys/class/power_supply` 对 shell uid 可读。 */
    const val DEFAULT_ROOT = "/sys/class/power_supply"

    // 平台 BatteryManager.BATTERY_PLUGGED_* 的位值。这里重复定义是因为本文件坚持不依赖
    // android.jar（否则离线测试跑不起来）；BatteryManagerBridge 另有同值常量。
    const val PLUGGED_AC = 1
    const val PLUGGED_USB = 2
    const val PLUGGED_WIRELESS = 4
    const val PLUGGED_DOCK = 8

    /** 测试注入点：指向一棵假的电源目录树（生产环境永远是 [DEFAULT_ROOT]）。 */
    @Volatile
    var root: File = File(DEFAULT_ROOT)

    /**
     * 一次采样的结果。每个字段都可以是 `null`，含义严格是「这次没读到」，而不是「读到了 false」——
     * 调用方必须能区分「未插电」和「不知道」，否则就会退回本文档开头描述的那个恒 false 缺陷。
     *
     * @param plugged `BatteryManager.BATTERY_PLUGGED_*` 位掩码；`null` = 没有任何可判读的
     *   供电节点（例如只有 `battery` 一个目录），此时插电方式未知。
     * @param charging `true` 在充电（含充到 100% 的 `full`）/ `false` 不在充电 / `null` 未知。
     * @param capacity 电量百分比（`0..100`），`null` = 没读到。
     * @param sources 读到的节点名，只用于日志排查。
     */
    data class Reading(
        val plugged: Int?,
        val charging: Boolean?,
        val capacity: Int?,
        val sources: List<String>,
    )

    /** 读生产路径（或测试注入的路径）。 */
    fun read(): Reading? = parse(root)

    /**
     * 解析一棵 `power_supply` 目录。
     *
     * 规则（全部来自内核 `power_supply` ABI，不猜设备私有实现）：
     *  - 子目录 `type` 为 `Battery` 的是电池本身：`status` 给出充电状态，`capacity` 给出百分比；
     *  - 其余子目录是供电口（`Mains` / `USB*` / `Wireless` / `Dock` 等）：优先看 `online`
     *    （`1` = 正在供电），没有 `online` 时看 `status`（`Charging` / `Full` / `Not charging`
     *    都代表接着电，只有 `Discharging` 代表没接）；
     *  - 插电方式 = 所有「正在供电」的供电口的位掩码按位或（与平台 `EXTRA_PLUGGED` 同语义）。
     *
     * @return `null` 表示这棵目录下一个可判读的节点都没有（权限不符 / 路径不存在 / 空目录）。
     */
    internal fun parse(dir: File): Reading? {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return null
        var readAnything = false
        var sawBattery = false
        var batteryStatus: Boolean? = null
        var capacity: Int? = null
        var powerSources = 0
        var sawSourceReading = false
        var pluggedBits = 0
        var anySourceCharging = false
        var sawSourceStatus = false
        val sources = ArrayList<String>()
        for (child in children) {
            if (!child.isDirectory) continue
            val type = readNode(File(child, "type"))?.lowercase() ?: continue
            readAnything = true
            sources.add(type)
            if (type == "battery") {
                sawBattery = true
                readNode(File(child, "capacity"))?.toIntOrNull()
                    ?.takeIf { it in 0..100 }?.let { capacity = it }
                statusToCharging(readNode(File(child, "status")))?.let { batteryStatus = it }
                continue
            }
            powerSources++
            val online = readNode(File(child, "online"))
            val status = readNode(File(child, "status"))
            if (status != null) {
                sawSourceStatus = true
                if (statusToCharging(status) == true) anySourceCharging = true
            }
            val powered = when {
                online != null -> online == "1" || online.equals("true", ignoreCase = true)
                status != null -> statusIsPowering(status)
                else -> false
            }
            if (online != null || status != null) sawSourceReading = true
            if (powered) pluggedBits = pluggedBits or bitForType(type)
        }
        if (!readAnything) return null
        // 一个供电口都读不到判据（只有 battery 目录，或者所有供电口都没有 online/status）时，
        // 插电方式是「未知」而不是「未插电」——把未知说成 0 正是本缺陷的原始形态。
        val plugged: Int? = if (powerSources > 0 && sawSourceReading) pluggedBits else null
        var charging = batteryStatus
        if (charging == null && sawSourceStatus) charging = anySourceCharging
        if (!sawBattery && !sawSourceReading) return null
        return Reading(plugged, charging, capacity, sources)
    }

    /** `Mains`/`USB*`/`Wireless`/`Dock` → `BATTERY_PLUGGED_*` 位；认不出的类型记 0 位。 */
    private fun bitForType(type: String): Int = when {
        type == "mains" || type == "ac" -> PLUGGED_AC
        type.startsWith("usb") -> PLUGGED_USB
        type == "wireless" -> PLUGGED_WIRELESS
        type == "dock" -> PLUGGED_DOCK
        else -> 0
    }

    /** 供电口 `status` 里哪些值代表「接着电」（`Not charging` = 接着但没在充，例如已到上限）。 */
    private fun statusIsPowering(status: String): Boolean = when (status.trim().lowercase()) {
        "charging", "full", "not charging", "not_charging" -> true
        else -> false
    }

    private fun statusToCharging(status: String?): Boolean? {
        return when (status?.trim()?.lowercase()) {
            "charging", "full" -> true
            "discharging", "not charging", "not_charging" -> false
            else -> null
        }
    }

    /**
     * 读一个 sysfs 节点。内核节点都很小，但仍然限长并在任何 I/O 错误上返回 `null`——
     * 这个对象会被判据在主线程调用，绝不能抛。
     */
    private fun readNode(file: File): String? {
        return runCatching {
            if (!file.isFile || file.length() > MAX_NODE_BYTES) return null
            file.readText().trim().take(MAX_NODE_CHARS)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private const val MAX_NODE_BYTES = 4096L
    private const val MAX_NODE_CHARS = 64
}
