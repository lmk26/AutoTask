/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.bridge.BluetoothLinkDecision
import top.xjunz.tasker.bridge.BluetoothLinkQuery

/**
 * 当前已连接的蓝牙设备：系统 API 的**主动查询**为主，广播事件的**缓存**兜底。
 *
 * 根因（2026-12-12 真机复现，用户截图为证）：
 *
 *  本对象原来只是一份「被动缓存」——只有 ACL 广播经 binder 转发进来时
 *  （[top.xjunz.tasker.service.ShizukuAutomatorService.onBluetoothDeviceConnected]）
 *  才会被写入。Android 17 上 Shizuku 特权进程收不到广播投递，唯一的广播来源是
 *  App 进程里 manifest 静态注册的
 *  [top.xjunz.tasker.task.event.BluetoothLinkReceiver]，它要经 binder 转发到自动化进程。
 *  转发链路一旦没建立（服务没连上、binder oneway 丢了、App 进程被杀），
 *  这份缓存就永远不会更新。
 *
 * 更致命的是三态被压成两态：查询失败 → 空集合 → 被当成「确认一台都没连」→
 * 「已连接蓝牙设备」恒 false，反相之后「未连接蓝牙设备」恒 **true**。用户截图里那个
 * 「时间变化时 → 如果 未连接蓝牙设备 → 延时3秒 → 震动」的任务因此每秒都在震动，
 * 而状态栏的蓝牙图标明明是连着的。
 *
 * 现在的策略：
 *
 *  1. [currentNames] / [currentAddresses] / [isAnyConnected] 每次都先问
 *     [BluetoothLinkQuery]（纯 binder 调用，特权进程可用，和音量/电池同类）；
 *  2. 采信规则交给 [BluetoothLinkDecision.resolve]（纯逻辑、可执行验证）；
 *  3. **三态透传**：[conditionQuery] 把「查询结果 + 缓存快照」一起交给
 *     [BluetoothLinkDecision.matchesCondition]，让「未知」能被判成
 *     「两个极性都不成立」，而不是悄悄变成「未连接」；
 *  4. 广播缓存仍在连接/断开时更新（无权限时它是唯一线索），并在查询成功时同步对齐。
 *
 * @author xjunz 2024/11/10
 */
object BluetoothConnectionCache {

    private val names = mutableSetOf<String>()

    private val addresses = mutableSetOf<String>()

    /**
     * 广播明确报告过「有连接」但查询只给出弱证据时的连接提示。
     *
     * 为什么不直接把它塞进 [names]：广播带来的是一台**具体设备**，已经在两个集合里了。
     * 这个标记只用于「查询弱空 + 广播说过连了」这一种组合，避免弱空把缓存盖掉。
     */
    @Volatile
    private var broadcastSawConnected: Boolean = false

    /**
     * 最近一次广播缓存的更新时间（[System.currentTimeMillis]），0 表示从未更新。
     *
     * 仅用于诊断日志：能回答「这份兜底数据到底有多旧」，这是排查时最缺的信息。
     */
    @Volatile
    private var lastBroadcastUpdateAt: Long = 0L

    /**
     * 最近一次系统查询是否成功。`false` 时 [currentNames] 等走广播缓存兜底。
     *
     * 仅用于诊断，判定本身在每次访问时重新做——**绝不缓存查询结果**，
     * 否则又变成「断开重连才生效」。
     */
    @Volatile
    private var lastQuerySucceeded: Boolean = false

    /** 当前已连接设备的名称集合（查询优先，查不到回退广播缓存）。 */
    val currentNames: Set<String>
        get() = resolve().names

    /** 当前已连接设备的 MAC 集合（统一大写；查询优先，查不到回退广播缓存）。 */
    val currentAddresses: Set<String>
        get() = resolve().addresses

    /**
     * 是否有任意蓝牙设备处于连接状态。
     *
     * 查询成功且为空 → false（**不读缓存**，这是关键：缓存里的旧设备不能让它误报为真）。
     * 查询不可用 → 退回广播缓存。
     */
    val isAnyConnected: Boolean
        get() = resolve().isNotEmpty()

    /**
     * 「已连接 / 未连接蓝牙设备」判据的**极性感知**答案。
     *
     * 与 [isAnyConnected] 的区别：这里保留「未知」这个第三态。
     * 查询 UNKNOWN 且缓存空时，**两个极性都返回 false** —— 不误报已连接，
     * 也不因为「读不到」就谎称「确认没连」而误触发任务。
     *
     * @param isInverted 条件是否被反相（「未连接蓝牙设备」）
     */
    fun matchesAnyConnected(isInverted: Boolean): Boolean {
        val context = sample()
        val hit = BluetoothLinkDecision.matchesCondition(
            context.query, isInverted, context.cachedNames, context.cachedAddresses
        )
        // 诊断：UNKNOWN 且缓存空时两个极性都不成立，这里必须留痕，
        // 否则用户只会看到「条件突然不触发了」而无从判断是修好了还是坏了。
        if (!hit && context.query is BluetoothLinkDecision.QueryResult.Unknown &&
            context.cachedNames.isEmpty() && context.cachedAddresses.isEmpty()
        ) {
            logcat(
                "BluetoothLinkQuery: permission OK but platform refused" +
                        " (condition UNKNOWN, isInverted=$isInverted)," +
                        " both polarities suppressed → not EMPTY"
            )
        }
        return hit
    }

    /**
     * 「当前连接的蓝牙设备名称是 X」判据的极性感知答案。
     *
     * 见 [BluetoothLinkDecision.matchesNameCondition] 的语义说明。
     */
    fun matchesConnectedName(target: String, isInverted: Boolean): Boolean {
        val context = sample()
        return BluetoothLinkDecision.matchesNameCondition(
            context.query, isInverted, target, context.cachedNames, context.cachedAddresses
        )
    }

    /** 一次采样：查询结果 + 对齐前的缓存快照。三者必须来自同一时刻，否则会互相矛盾。 */
    private class Sample(
        val query: BluetoothLinkDecision.QueryResult,
        val cachedNames: Set<String>,
        val cachedAddresses: Set<String>
    )

    /**
     * 采样一次：查系统 → 取缓存快照 → 把缓存对齐到真实结果。
     *
     * 三件事在同一个持锁段里完成，避免「查询在锁外、对齐在锁内」时被广播事件
     * 插进来导致缓存在两次读取之间变化。
     */
    private fun sample(): Sample {
        val query = queryNow()
        synchronized(this) {
            val cachedNames = names.toSet()
            val cachedAddresses = addresses.toSet()
            syncCacheToSnapshot(query)
            return Sample(query, cachedNames, cachedAddresses)
        }
    }

    /**
     * 合成当前应采信的集合对。
     *
     * 内部做一次新鲜的系统查询并把缓存对齐到真实快照，让后续「查询不可用」时的
     * 兜底数据也不再过期。
     */
    private fun resolve(): BluetoothLinkDecision.Snapshot {
        val context = sample()
        return BluetoothLinkDecision.resolve(
            context.query, context.cachedNames, context.cachedAddresses
        )
    }

    /**
     * 把广播缓存对齐到刚查到的真实快照（查询失败/弱空时不动缓存）。
     *
     * 必须在持有锁内调用。
     */
    private fun syncCacheToSnapshot(query: BluetoothLinkDecision.QueryResult) {
        if (query !is BluetoothLinkDecision.QueryResult.Known) return
        val snapshot = query.snapshot
        // 只有强答案才允许把缓存改写成「空」，弱空/未知都不许覆盖真实广播。
        val authoritative = snapshot.isNotEmpty() ||
                query.confidence == BluetoothLinkDecision.Confidence.STRONG
        if (!authoritative) return
        if (names != snapshot.names) {
            names.clear()
            names.addAll(snapshot.names)
        }
        if (addresses != snapshot.addresses) {
            addresses.clear()
            addresses.addAll(snapshot.addresses)
        }
        if (snapshot.isNotEmpty()) broadcastSawConnected = true
    }

    /**
     * 向系统查一次。这是**唯一**的查询入口。
     *
     * 「查不到」在这里表达为 [BluetoothLinkDecision.QueryResult.Unknown]，
     * **绝不允许**再被压成空集合 —— 那是本轮修复的核心。
     */
    private fun queryNow(): BluetoothLinkDecision.QueryResult {
        val query = runCatching { BluetoothLinkQuery.queryConnectedDevices() }
            .onFailure {
                logcat("BluetoothConnectionCache: query failed - ${it.message}")
            }
            .getOrElse {
                BluetoothLinkDecision.QueryResult.Unknown("query threw: ${it.message}")
            }
        lastQuerySucceeded = query is BluetoothLinkDecision.QueryResult.Known
        return query
    }

    @Synchronized
    fun onDeviceConnected(name: String, address: String) {
        lastBroadcastUpdateAt = System.currentTimeMillis()
        if (name.isNotBlank()) names.add(name)
        if (address.isNotBlank()) addresses.add(address.uppercase())
        broadcastSawConnected = true
    }

    @Synchronized
    fun onDeviceDisconnected(name: String, address: String) {
        lastBroadcastUpdateAt = System.currentTimeMillis()
        if (name.isNotBlank()) names.remove(name)
        if (address.isNotBlank()) addresses.remove(address.uppercase())
        if (names.isEmpty() && addresses.isEmpty()) broadcastSawConnected = false
    }

    @Synchronized
    fun clear() {
        names.clear()
        addresses.clear()
        broadcastSawConnected = false
        lastBroadcastUpdateAt = 0L
        lastQuerySucceeded = false
    }

    /** 诊断用：广播缓存最后一次更新的时间戳（0 = 从未更新）。 */
    @Synchronized
    fun lastBroadcastUpdateTimestamp(): Long = lastBroadcastUpdateAt

    /** 诊断用：最近一次系统查询是否成功。 */
    fun lastSystemQuerySucceeded(): Boolean = lastQuerySucceeded

    /** 诊断用：广播是否报告过连接（用于区分「从没连过」和「曾经连过」）。 */
    fun lastBroadcastSawConnected(): Boolean = broadcastSawConnected
}
