/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import top.xjunz.shared.trace.logcat

/**
 * 蓝牙链路状态的「主动查询」数据源。
 *
 * 为什么需要它：Android 17 上 Shizuku 特权进程注册不了动态广播（收不到投递），
 * 而 manifest 静态注册的 [top.xjunz.tasker.task.event.BluetoothLinkReceiver] 只活在
 * App 进程里，必须经 binder 转发才能到达自动化进程。转发链路一旦没连上，
 * 「已连接蓝牙设备」/「当前连接的蓝牙设备名称是」就永远读到过期的缓存，
 * 表现为用户报的「断开重连才生效」。
 *
 * ## 本轮（2026-12-12）修掉的两个真问题
 *
 * ### 问题一：把「查不到」当成「确定没有」（三态被击穿）
 *
 * 旧代码在这里写成：
 * ```kotlin
 * runCatching { manager.getConnectedDevices(profile) }
 *     .getOrNull().orEmpty()      // ← null 被吞成空集合
 *     .forEach(::offer)
 * ```
 * 每层 `runCatching{}.getOrNull()` 都把异常吞掉，最终**返回空集合（非 null）**。
 * 而 [BluetoothLinkDecision.resolve] 当时无条件采信非 null 结果 ⇒ 空集合成了权威答案
 * ⇒「已连接」恒 false、「未连接」恒 true（用户截图里那个每秒震动的任务）。
 *
 * 现在：**只有「至少一次调用真的成功返回」时，空集合才可信**；全部失败返回
 * [BluetoothLinkDecision.QueryResult.Unknown]。判定权在
 * [BluetoothLinkDecision]，本对象只负责如实汇报「这次调用到底成没成」。
 *
 * ### 问题二：`getConnectedDevices(profile)` 的 profile 契约被用错了
 *
 * 构建 SDK（android-35/36 的 `android-stubs-src.jar`）里该方法的 javadoc 写得很明确：
 * ```
 * @param profile GATT or GATT_SERVER
 * @return List of devices. The list will be empty on error.   ← 注意：出错返回空表
 * ```
 * 也就是说拿 `HEADSET` / `A2DP` 去调它**不在公开契约内**，多数实现只把它转给 GATT
 * 那条路径，于是：
 *  - 返回值根本不含耳机/音箱（A2DP/HEADSET）的连接；
 *  - 「出错」被文档规定为**返回空表**，而不是抛异常 —— 正好落进问题一的陷阱。
 *
 * 旧代码把它排在四条数据源的第 2 位并且「任何一条给出确定答案就停」，所以一条
 * 恒空且不报错的查询就把后面真正有用的路径全挡住了。
 *
 * 现在按公开契约分工：
 *  - 「**有没有**设备连着」→ `BluetoothAdapter.getProfileConnectionState(HEADSET/A2DP)`
 *    （javadoc 明确支持 HEADSET/A2DP，且**不需要异步代理**）；
 *  - 「连的**是哪台**」→ `BluetoothAdapter.bondedDevices` + 逐台
 *    `BluetoothManager.getConnectionState(device, profile)`（公开 API，逐台 binder 调用）；
 *  - `BluetoothManager.getConnectedDevices` **不再**当成主数据源，只在 GATT 上作为补充。
 *
 * ## 设计约束（每一条都对应一个曾经的坑）
 *  1. **永不抛异常**：所有平台调用都过 `runCatching`，但**失败必须可分辨** ——
 *     不再用 `orEmpty()` 把失败抹平成空集合。
 *  2. **「查不到」与「确实没连接」严格区分**：见 [BluetoothLinkDecision.QueryResult]。
 *  3. **不用 `checkCallingOrSelfPermission` 当判据**：它查的是当前进程 uid（shell=2000）
 *     的静态授权，在特权进程里**恒为 true**，发现不了 Binder 侧的归属校验失败。
 *     真正的判据是「这次调用是否真的成功返回了」，权限自检只用来生成更精确的
 *     诊断信息（[hasConnectPermission]）。
 *  4. `getBondedDevices()` 需要 `BLUETOOTH_CONNECT`（API 31+），失败时返回 `null`
 *     而不是空表，让 UI 能优雅降级回文本输入。
 *  5. **失败路径必须可观测**（[notePlatformRefused]）：修复前整条链路全静默，
 *     真机出问题时连一行日志都没有。
 *
 * @author xjunz 2024/11/10
 */
object BluetoothLinkQuery {

    /**
     * 能够代表「已连接某台设备」的 profile。
     *
     * `GATT` 必须包含：BLE 设备（手环、手表）只在 GATT 上出现，
     * 不含它会让这类设备永远判为未连接。
     */
    private val MONITORED_PROFILES = intArrayOf(
        BluetoothProfile.HEADSET,
        BluetoothProfile.A2DP,
        BluetoothProfile.GATT
    )

    /**
     * 只有这几个 profile 在 `BluetoothManager.getConnectedDevices` 的公开契约内。
     *
     * 见类注释「问题二」：拿 HEADSET/A2DP 去调它不在契约内，且出错时返回空表。
     * 因此它只作为 GATT 的补充数据源，**不能**用它的空表去否定耳机/音箱的连接。
     */
    private val CONNECTED_DEVICES_CONTRACT_PROFILES = intArrayOf(
        BluetoothProfile.GATT
    )

    private val context: Context get() = ContextBridge.getContext()

    private val bluetoothManager: BluetoothManager? by lazy {
        runCatching {
            context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        }.onFailure {
            logcat("BluetoothLinkQuery: getSystemService(BLUETOOTH_SERVICE) failed - ${it.message}")
        }.getOrNull()
    }

    private val adapter: BluetoothAdapter? by lazy {
        runCatching {
            bluetoothManager?.adapter
        }.onFailure {
            logcat("BluetoothLinkQuery: adapter unavailable - ${it.message}")
        }.getOrNull()
    }

    /**
     * `BLUETOOTH_CONNECT` 是否可用。
     *
     * **注意：这不是判定「蓝牙查询能不能用」的判据。** 它查的是当前进程 uid
     * （特权进程里是 shell=2000）的静态授权，在特权进程里恒为 `true`，对
     * Binder 侧的归属校验失败毫无察觉。它只用于：
     *  - 生成更精确的诊断信息（区分「没授权」和「有授权但被拒」）；
     *  - UI 侧决定要不要引导用户去授权。
     *
     * API 31 以下该权限不存在，蓝牙查询对所有 App 开放，因此直接返回 `true`。
     */
    fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return runCatching {
            context.checkCallingOrSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /**
     * 蓝牙开关是否打开；`null` 表示查不到（无权限 / 无 adapter / 平台拒绝）。
     */
    fun isEnabledOrNull(): Boolean? {
        val adapter = adapter ?: return null
        return runCatching { adapter.isEnabled }
            .onFailure {
                logcat("BluetoothLinkQuery: isEnabled failed - ${it.message}")
            }.getOrNull()
    }

    // ------------------------------------------------------------------ 诊断
    //
    // 修复前这条链路**完全静默**：权限自检通过、每次查询都失败、返回值看起来正常，
    // 于是真机上没有任何可查的证据。下面两个计数器让「权限 OK 但平台拒绝」变成
    // 一行可持久化的诊断（TraceFileLog 的 PERSIST_KEYS 里有 BluetoothLinkQuery:）。

    /** 「本地权限自检通过，但平台调用失败」的累计次数（仅诊断）。 */
    @Volatile
    private var platformRefusedCount: Long = 0L

    /** 上一次打出「平台拒绝」诊断行的时刻，用于节流（条件每秒求值，不能刷屏）。 */
    @Volatile
    private var lastRefusedLogAt: Long = 0L

    /** 诊断节流窗口：同一条诊断最多每 60 秒写一次。 */
    private const val REFUSED_LOG_INTERVAL_MS = 60_000L

    /**
     * 记录一次「权限自检通过但平台调用没成功」，并**节流**地写一行可持久化诊断。
     *
     * 这行是用户报的 2.2 在导出的 trace.log 里唯一的可观测入口。必须节流：条件型判据
     * 每秒求值一次，不节流会把 trace 的 3h 窗口在几分钟内冲掉（那正是这个文件存在的意义）。
     *
     * @param operation 哪个调用失败了（`getConnectedDevices` / `bondedDevices` / …）
     * @param error 异常信息；`null` 表示「没抛异常，但按文档约定返回了不可信的空表」
     */
    private fun notePlatformRefused(operation: String, error: String?) {
        platformRefusedCount++
        val now = System.currentTimeMillis()
        if (now - lastRefusedLogAt < REFUSED_LOG_INTERVAL_MS) return
        lastRefusedLogAt = now
        val permission = hasConnectPermission()
        val detail = error?.let { "threw $it" } ?: "returned empty (documented error shape)"
        // 这一行的措辞是验收断言的一部分（verify_fix.py 逐字匹配），改动请同步。
        logcat(
            "BluetoothLinkQuery: permission OK but platform refused" +
                    " (permission=$permission, operation=$operation, $detail," +
                    " count=$platformRefusedCount) → returning UNKNOWN not EMPTY"
        )
    }

    /**
     * 「这一层到底跑过没有 / 在哪一层降级了」的**单行可持久化**诊断。
     *
     * ## 为什么需要它（2026-12-13 的教训）
     *
     * 上一轮把新实现写进了 `ConnectionCriterionRegistry`，而用户点的是
     * `NetworkCriterionRegistry`（分类「网络状态」）里的**另一对**选项。
     * 真机 trace.log 里 `BluetoothLinkQuery:` 命中 **0 次** —— 但当时无从区分
     * 下面四种情况，只能靠猜：
     *
     *  1. 判据没被实例化（注册表指错，实际发生的就是这种）；
     *  2. 判据跑了但走了另一条数据源；
     *  3. 日志打了但没进 `PERSIST_KEYS`，被过滤掉；
     *  4. 特权进程的日志根本没落到这个文件。
     *
     * 所以每一层都必须**自报家门**，而且**首条必须立即输出** —— 60 秒节流
     * 到"首条也不见"正是第 2 种与第 1 种无法区分的根源。
     *
     * ## 节流策略
     *
     * 每个 [stage] 各自独立计数：**第一次**（count==0）无条件放行，
     * 之后每 [REFUSED_LOG_INTERVAL_MS] 一次。条件型判据每秒求值，
     * 不节流会在几分钟内冲掉 3h/4MB 窗口；而首条立即输出保证
     * 「装了新版 → 看一眼日志」就能确定链路有没有走进去。
     *
     * @param stage 层级标识，例如 `criterion-evaluated anyConnected`、
     *        `query-layer permission`、`ipc-layer timeout`。这一串必须稳定，
     *        它是验收断言（verify_fix.py）逐字匹配的对象。
     * @param detail 附加细节（可空）
     */
    fun diag(stage: String, detail: String? = null) {
        val now = System.currentTimeMillis()
        val last = synchronized(diagStamps) {
            val prev = diagStamps[stage] ?: 0L
            if (prev != 0L && now - prev < REFUSED_LOG_INTERVAL_MS) return
            diagStamps[stage] = now
            prev
        }
        val first = last == 0L
        val suffix = detail?.let { ", $it" } ?: ""
        logcat(
            "BluetoothLinkQuery: stage=$stage first=$first" +
                    " permission=${hasConnectPermission()}" +
                    " shell=${top.xjunz.shared.utils.OsUtil.isInShellProcess}" +
                    " sdk=${Build.VERSION.SDK_INT}$suffix"
        )
    }

    /** 按 [stage] 分开的节流时间戳。见 [diag]。 */
    private val diagStamps = HashMap<String, Long>()

    /**
     * 只输出**第一条**（放行一次），用于「证明这段代码被执行过」。
     *
     * 与 [diag] 的区别：这里不参与 60s 节流循环，全程只打一行。
     * 判据每加入一处调用点就用它 —— 它回答的是「这个类被实例化并被求值过吗」，
     * 而这个问题的答案在 2026-12-13 那一轮是**无从得知**的。
     */
    fun diagOnFirstUse(stage: String) {
        val shouldLog = synchronized(diagStamps) {
            diagStamps.putIfAbsent("first-use:$stage", System.currentTimeMillis()) == null
        }
        if (!shouldLog) return
        logcat(
            "BluetoothLinkQuery: stage=$stage first=true" +
                    " permission=${hasConnectPermission()}" +
                    " shell=${top.xjunz.shared.utils.OsUtil.isInShellProcess}" +
                    " sdk=${Build.VERSION.SDK_INT}"
        )
    }

    /** 诊断用：累计被平台拒绝的次数（0 表示这条链路从没失败过）。 */
    fun platformRefusedTotal(): Long = platformRefusedCount

    /** 诊断用：把计数归零（测试与「重置诊断」入口用）。 */
    fun resetDiagnostics() {
        platformRefusedCount = 0L
        lastRefusedLogAt = 0L
        synchronized(diagStamps) { diagStamps.clear() }
    }

    // ------------------------------------------------------------------ 查询

    /**
     * 当前处于连接状态的设备快照。
     *
     * 数据源按公开契约分工（见类注释「问题二」）：
     *  1. **蓝牙关闭** → [BluetoothLinkDecision.QueryResult.Known] 空快照（确定没连）；
     *  2. **profile 级连接状态**（`adapter.getProfileConnectionState`，支持 HEADSET/A2DP，
     *     不需要异步代理）→ 回答「**有没有**连着」，答「有」时置 `connectedHint`；
     *  3. **已配对设备 + 逐台 `getConnectionState`** → 回答「连的**是哪台**」；
     *  4. **GATT 的 `getConnectedDevices`** → 契约内，作为 BLE 设备的补充。
     *
     * 「确认一台都没连」这个强结论只在第 2/3 步**都真的成功返回**时才给出；
     * 任何一步全部失败都会让结果降级，全部失败则是
     * [BluetoothLinkDecision.QueryResult.Unknown]（**不是**空集合）。
     *
     * @return 三态结果，永不为 null
     */
    fun queryConnectedDevices(): BluetoothLinkDecision.QueryResult {
        // 这两个属性本身是 by lazy + runCatching，取不到就是 null。
        // 注意不要用同名的局部 val 遮蔽它们（`val adapter = runCatching { adapter }`
        // 里的 adapter 会自引用）。
        val manager = bluetoothManager
        val bt = adapter
        if (manager == null || bt == null) {
            notePlatformRefused("getSystemService(BLUETOOTH_SERVICE)/adapter", null)
            diag("layer-service", "manager=${manager != null} adapter=${bt != null}")
            return BluetoothLinkDecision.QueryResult.Unknown("bluetooth service unavailable")
        }
        diag("layer-service", "manager=true adapter=true")

        // 1) 蓝牙关着，确定没连接。这一步成功本身就是一个强答案。
        val enabled = runCatching { bt.isEnabled }.getOrElse { error ->
            notePlatformRefused("isEnabled", error.message)
            diag("layer-enabled", "threw=${error.javaClass.simpleName}")
            return BluetoothLinkDecision.QueryResult.Unknown("isEnabled failed: ${error.message}")
        }
        if (!enabled) {
            diag("layer-enabled", "bluetooth=OFF -> STRONG empty (determinate)")
            return BluetoothLinkDecision.QueryResult.Known(
                BluetoothLinkDecision.Snapshot(emptySet(), emptySet(), false),
                BluetoothLinkDecision.Confidence.STRONG
            )
        }
        diag("layer-enabled", "bluetooth=ON")

        val devices = LinkedHashMap<String, BluetoothDevice>()

        fun offer(device: BluetoothDevice) {
            val address = runCatching { device.address }.getOrNull()
            if (!address.isNullOrBlank() && !devices.containsKey(address)) {
                devices[address] = device
            }
        }

        // 2) profile 级「有没有连着」——HEADSET/A2DP 在公开契约内，且不需要异步代理。
        //    这是修复 profile 契约 bug 的关键一步：它能在代理未就绪时立刻回答「连了」。
        var connectedHint = false
        var profileStateOk = 0
        for (profile in MONITORED_PROFILES) {
            runCatching { bt.getProfileConnectionState(profile) }
                .onSuccess { state ->
                    profileStateOk++
                    if (state == BluetoothAdapter.STATE_CONNECTED) connectedHint = true
                }
                .onFailure { notePlatformRefused("getProfileConnectionState($profile)", it.message) }
        }
        diag(
            "layer-profile-state",
            "answered=$profileStateOk/${MONITORED_PROFILES.size} connectedHint=$connectedHint"
        )

        // 3) 「连的是哪台」——已配对设备 + 逐台公开 API。这一步成功才让「空」可信。
        var bondQueryOk = false
        val bonded = bondedDevices(bt)
        diag("layer-bonded", if (bonded == null) "refused/null" else "ok size=${bonded.size}")
        if (bonded != null) {
            bondQueryOk = true
            bonded.forEach { device ->
                val connected = MONITORED_PROFILES.any { profile ->
                    runCatching {
                        manager.getConnectionState(device, profile) ==
                                BluetoothProfile.STATE_CONNECTED
                    }.getOrDefault(false)
                }
                if (connected) offer(device)
            }
        }

        // 4) GATT 的 getConnectedDevices 在公开契约内（@param profile GATT or GATT_SERVER），
        //    作为 BLE 设备的补充。**注意它文档规定「出错返回空表」**，所以它的空表
        //    不能当独立证据用；这里只在它真的给出设备时采信。
        for (profile in CONNECTED_DEVICES_CONTRACT_PROFILES) {
            runCatching { manager.getConnectedDevices(profile) }
                .onSuccess { list -> list?.forEach(::offer) }
                .onFailure { notePlatformRefused("getConnectedDevices($profile)", it.message) }
        }

        // 代理缓存（异步就绪，命中时是最准的一份）。代理未就绪返回 Unavailable，
        // 那种情况**不算证据**，不会让一次「空」变成可信答案。
        for (profile in MONITORED_PROFILES) {
            when (val fromProxy = BluetoothProfileProxyCache.getConnectedDevices(context, profile)) {
                is BluetoothProfileProxyCache.ProfileDevices.Known ->
                    fromProxy.devices.forEach(::offer)
                is BluetoothProfileProxyCache.ProfileDevices.Unavailable -> {
                    // 「代理没就绪」是独立的一层降级，必须能被 trace.log 看见：
                    // 它和「确实没连」在旧实现里是同一个空列表。
                    diag("layer-proxy-not-ready", "profile=$profile reason=${fromProxy.reason}")
                }
            }
        }

        // 空表可信度：只有「profile 状态全部答上来」且「已配对列表读到了」才算强答案。
        // 否则这份「空」只是覆盖不全，不能拿去否定广播缓存（见 resolve 规则 3）。
        val strong = profileStateOk == MONITORED_PROFILES.size && bondQueryOk
        if (!strong && devices.isEmpty() && !connectedHint) {
            notePlatformRefused(
                "profileState($profileStateOk/${MONITORED_PROFILES.size}),bonded=$bondQueryOk",
                null
            )
            return BluetoothLinkDecision.QueryResult.Unknown("incomplete profile coverage")
        }

        val snapshot = BluetoothLinkDecision.Snapshot(
            names = devices.values.mapNotNull(::deviceDisplayName).toSet(),
            addresses = devices.keys.map { it.uppercase() }.toSet(),
            connectedHint = connectedHint
        )
        return BluetoothLinkDecision.QueryResult.Known(
            snapshot,
            if (strong) BluetoothLinkDecision.Confidence.STRONG
            else BluetoothLinkDecision.Confidence.WEAK
        )
    }

    /**
     * 已配对设备（MAC → device）。读不到返回 `null`（**不是空集合**）。
     *
     * `getBondedDevices` 的文档说明：`@return … or null on error`，且蓝牙关闭时返回
     * 空集合。两种情况必须区分，否则「读不到」会被当成「一台都没配对」。
     */
    private fun bondedDevices(adapter: BluetoothAdapter): Set<BluetoothDevice>? {
        return runCatching { adapter.bondedDevices }.onFailure {
            notePlatformRefused("bondedDevices", it.message)
        }.getOrNull()
    }

    /**
     * 设备名；读不到名字时退化为 MAC，两者都读不到返回 `null`。
     *
     * 读 `device.name` 需要 `BLUETOOTH_CONNECT`，无权限时平台返回 `null`，
     * 这不是「设备没名字」而是「读不到」，所以这里**允许**退化成 MAC：
     * 判据同时支持按名称和 MAC 配置，退化后按 MAC 配置的规则仍然生效。
     */
    fun deviceDisplayName(device: BluetoothDevice): String? {
        val name = runCatching { device.name }.getOrNull()
        val address = runCatching { device.address }.getOrNull()
        return when {
            !name.isNullOrBlank() -> name
            !address.isNullOrBlank() -> address
            else -> null
        }
    }

    /**
     * 当前已连接设备的名称集合。
     *
     * @return 名称集合，或 `null` 表示查不到。空集合 = 确实没连。
     */
    fun queryConnectedDeviceNames(): Set<String>? {
        return when (val result = queryConnectedDevices()) {
            is BluetoothLinkDecision.QueryResult.Unknown -> null
            is BluetoothLinkDecision.QueryResult.Known -> result.snapshot.names
        }
    }

    /**
     * 当前已连接设备的 MAC 集合（统一大写，便于与用户配置的值比较）。
     *
     * @return MAC 集合，或 `null` 表示查不到。
     */
    fun queryConnectedDeviceAddresses(): Set<String>? {
        return when (val result = queryConnectedDevices()) {
            is BluetoothLinkDecision.QueryResult.Unknown -> null
            is BluetoothLinkDecision.QueryResult.Known -> result.snapshot.addresses
        }
    }

    /**
     * 已配对设备列表，供「当前连接的蓝牙设备名称是」的参数编辑器做自动填充。
     *
     * 这是 2.2.1 暴露给 UI 的唯一入口。**运行在 App 进程**（参数编辑器是 UI），
     * 所以这里 `hasConnectPermission()` 看到的是 App 自己的真实授权，而不是 shell 的。
     *
     * @return 已配对设备（按名称排序，已连接优先）；`null` 表示取不到（无权限 /
     *         adapter 缺失 / 平台拒绝）。**`null` 与空列表必须区分**：前者 UI 要
     *         优雅降级回纯文本输入，后者说明设备确实一台都没配对过。
     */
    fun queryBondedDeviceNames(): List<String>? {
        val permission = hasConnectPermission()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !permission) {
            // 2.2.1 的真因就是走到这里：App 进程里 BLUETOOTH_CONNECT 没被授予。
            // 修复前这一行只写 logcat（而 logcat 会被冲掉），UI 也完全不提示，
            // 用户只看到一个空文本框。现在 UI 会据此给出「去授权」的明确提示。
            logcat(
                "BluetoothLinkQuery: getBondedDevices needs BLUETOOTH_CONNECT" +
                        " (app process, granted=false), degrading to text input"
            )
            return null
        }
        val btAdapter = adapter ?: run {
            notePlatformRefused("adapter(unavailable for bondedDevices)", null)
            return null
        }
        val bonded = bondedDevices(btAdapter) ?: return null
        if (bonded.isEmpty()) {
            // 确实是「一台都没配对过」，不是失败。这是可信的空列表。
            return emptyList()
        }
        val manager = bluetoothManager
        return runCatching {
            bonded.mapNotNull { device ->
                deviceDisplayName(device)?.let { name ->
                    // 已连接的排前面。这里必须用公开的
                    // BluetoothManager.getConnectionState：BluetoothDevice.isConnected()
                    // 是 @hide 方法，编译期不可见，且非 SDK 接口限制在 Android 9+
                    // 一律生效（本 App 虽然开了 hiddenapi 豁免，但没必要为一个排序
                    // 依赖私有 API）。
                    val connected = manager != null && MONITORED_PROFILES.any { profile ->
                        runCatching {
                            manager.getConnectionState(device, profile) ==
                                    BluetoothProfile.STATE_CONNECTED
                        }.getOrDefault(false)
                    }
                    name to connected
                }
            }
                // 已连接的排前面：用户最可能就是要选当前正连着的那台。
                .sortedWith(compareByDescending<Pair<String, Boolean>> { it.second }
                    .thenBy { it.first.lowercase() })
                .map { it.first }
                .distinct()
        }.onFailure {
            notePlatformRefused("queryBondedDeviceNames", it.message)
        }.getOrNull()
    }
}
