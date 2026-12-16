/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

/**
 * 蓝牙链路判断的**纯逻辑**（无 Android 依赖）。
 *
 * 为什么单独抽出来：修复前的根因不是「API 调用写错了」，而是**三态判断被压成了两态**——
 * 「查不到」被当成「没连接」，于是「已连接蓝牙设备」恒为 false、反相之后「未连接蓝牙设备」
 * 恒为 true（用户 2026-12-12 的截图正是这一张：蓝牙图标明明是连着的，任务却每秒都判
 * 「未连接」并去震动）。这种错误无法靠读 Android 源码发现，只能靠**执行**来证明。
 * 本对象没有任何 Android import，可以被 verify_fix.py 用真实 kotlinc 编译并在普通 JVM
 * 上跑断言，所以「查询失败 != 确实没连」「UNKNOWN 时两个极性都判 false」这些规则是被
 * 执行证明的，而不是被 grep 猜出来的。
 *
 * 调用方（[BluetoothConnectionCache] / [BluetoothLinkQuery] / 判据）只做 I/O 和适配，
 * 所有「取哪个值、怎么比较、算不算数」的决定都在这里。
 *
 * @author xjunz 2024/11/10
 */
object BluetoothLinkDecision {

    /**
     * 一次查询结果的合成快照。
     *
     * [names] / [addresses] 来自**同一次**系统查询，避免两个集合来自两次不同的采样
     * 而互相矛盾（例如名称说连着、地址说没连）。
     *
     * [connectedHint] 解决了一个只能靠 profile 级 API 回答的情况：`BluetoothAdapter
     * .getProfileConnectionState(HEADSET/A2DP)` 能**确定**「某个设备连着」，但公开 API
     * 拿不到「是哪一台」（`BluetoothProfile.connectedDevices()` 需要异步代理就绪）。
     * 这种「连接了但说不出名字」的状态必须能和「确认没连」区分开，否则「已连接蓝牙设备」
     * 会在代理未就绪时误判为 false —— 也是一条 `断开重连才生效` 的来源。
     */
    data class Snapshot(
        val names: Set<String>,
        val addresses: Set<String>,
        val connectedHint: Boolean = false
    ) {

        /** 「有没有设备连着」的答案。hint 也算数（profile 级状态确定连了）。 */
        fun isNotEmpty(): Boolean = connectedHint || names.isNotEmpty() || addresses.isNotEmpty()

        /** 一台都没连（hint 为 false 且两个集合都空）。 */
        fun isEmpty(): Boolean = !isNotEmpty()
    }

    /**
     * 查询结果的三态。
     *
     * 这是本轮修复的**核心类型**：修复前 [BluetoothLinkQuery] 用「空集合」同时表示
     * 「确实一台都没连」和「一条查询都失败了」，而 `resolve` 又无条件采信非 null 的结果，
     * 于是后一种情况被当成权威答案，缓存兜底永远轮不到。
     *
     *  - [Known]  ：至少一次平台调用**真的成功返回**了。空集合在这里才是可信答案。
     *  - [Unknown]：所有平台调用都失败（无权限 / 归属校验拒绝 / adapter 缺失 /
     *               蓝牙服务不可用）。**必须**回退广播缓存，且条件判 UNKNOWN 时
     *               两个极性都不能成立（否则「未连接」会误触发）。
     */
    sealed class QueryResult {

        /** 查询成功。[snapshot] 即使是空的也是**确定**答案。 */
        data class Known(val snapshot: Snapshot, val confidence: Confidence = Confidence.STRONG) :
            QueryResult()

        /**
         * 查询失败。[reason] 只用于日志，不参与判定，但它是排障的唯一线索
         * （修复前这种情况完全静默）。
         */
        data class Unknown(val reason: String) : QueryResult()
    }

    /**
     * 「成功返回」的可信度。
     *
     * 为什么需要它：`BluetoothManager.getConnectedDevices(profile)` 的公开契约只覆盖
     * GATT / GATT_SERVER，且**文档明确「出错时返回空表」**；`bondedDevices` 在
     * 蓝牙关闭时也返回空表。因此一次「成功但覆盖不全」的空查询不足以支撑
     * 「确认一台都没连」这个强结论。只有逐台设备/逐 profile 都确认过
     * （[Confidence.STRONG]）的空集合才可以覆盖缓存里的连接记录。
     */
    enum class Confidence {
        /** 只从部分 profile 得到结果；空集合不足以否定缓存。 */
        WEAK,

        /** 查询覆盖了全部受监控 profile；空集合是确定答案。 */
        STRONG;

        fun atLeast(other: Confidence): Confidence {
            return if (this == STRONG || other == STRONG) STRONG else WEAK
        }
    }

    /**
     * 把「系统查询结果」和「广播缓存」合成**最终应采信的集合对**。
     *
     * 规则（这是 2.2 的核心）：
     *  1. [query] 为 [QueryResult.Known] 且（非空 或 [Confidence.STRONG]）时以它为准 ——
     *     空集合是**可信答案**，此时**绝不能**拿广播缓存里的旧数据把它盖回去，
     *     否则就是「断开重连才生效」那个 bug；
     *  2. [query] 为 [QueryResult.Unknown]（无权限 / 归属拒绝 / adapter 缺失 / 蓝牙服务
     *     不可用）时，回退到广播缓存 [cachedNames] / [cachedAddresses]；
     *  3. [QueryResult.Known] 但**空且 WEAK** 时，同样回退缓存：这种情况说明查询只覆盖了
     *     部分 profile，一个不完整的「空」不足以否定缓存里真实发生过的连接事件；
     *  4. MAC 统一大写、名称去首尾空白后去重，保证比较口径一致。
     *
     * @param query 系统主动查询的三态结果
     * @param cachedNames 广播缓存里的名称（连接/断开事件维护的兜底数据）
     * @param cachedAddresses 广播缓存里的地址
     * @return **永远非 null** 的最终快照。调用方不需要再判空。
     */
    fun resolve(
        query: QueryResult,
        cachedNames: Set<String>,
        cachedAddresses: Set<String>
    ): Snapshot {
        return when (query) {
            is QueryResult.Unknown -> normalize(cachedNames, cachedAddresses, false)
            is QueryResult.Known -> {
                val snapshot = query.snapshot
                val authoritative = snapshot.isNotEmpty() || query.confidence == Confidence.STRONG
                if (authoritative) {
                    // 查询成功且可信：空也罢、有也罢，都是真答案。缓存被丢弃是**故意**的。
                    normalize(snapshot.names, snapshot.addresses, snapshot.connectedHint)
                } else {
                    // 查询成功但「空且弱」：只覆盖了部分 profile，不足以否定缓存。
                    normalize(cachedNames, cachedAddresses, false)
                }
            }
        }
    }

    /**
     * 兼容旧调用点的两态入口（`null` = 查不到）。
     *
     * 新代码请直接用三态重载；这个重载保留是为了让「把 `Snapshot?` 当三态用」的
     * 老写法仍然走正确的分支，而不是被迫一次性改完所有调用点。
     *
     * `null` 映射为 [QueryResult.Unknown]，非 null 映射为 [Confidence.STRONG]
     * （调用方已经明确表达了「这是确定答案」）。
     */
    fun resolve(
        queryResult: Snapshot?,
        cachedNames: Set<String>,
        cachedAddresses: Set<String>
    ): Snapshot {
        val query = if (queryResult == null) {
            QueryResult.Unknown("no snapshot")
        } else {
            QueryResult.Known(queryResult, Confidence.STRONG)
        }
        return resolve(query, cachedNames, cachedAddresses)
    }

    /**
     * 「已连接 / 未连接蓝牙设备」的最终布尔答案，**极性感知**。
     *
     * 这是用户 2026-12-12 那条证据要求的语义：
     * 查询 UNKNOWN 且缓存也空时，我们**既不知道连了也知道没连**，两个极性都必须判 false：
     *  - 「已连接蓝牙设备」false —— 不误报已连接；
     *  - 「未连接蓝牙设备」也 false —— 不因为「读不到」就谎称「确认没连」而误触发任务。
     *
     * 修复前「未连接」恒为 true 正是用户截图里那个每秒震动 3 秒的任务。
     * 这与 `KeyguardLockedCriterion` 的三态处理是同一套语义（读不到时两个极性都不成立）。
     *
     * @param isInverted 条件是否被反相（「未连接」/「不是已连接」）
     * @return true = 条件成立；false = 不成立（含「未知」）
     */
    fun matchesCondition(
        query: QueryResult,
        isInverted: Boolean,
        cachedNames: Set<String>,
        cachedAddresses: Set<String>
    ): Boolean {
        val snapshot = resolve(query, cachedNames, cachedAddresses)
        if (snapshot.isNotEmpty()) {
            // 有确定的连接（含「连了但说不出是哪台」）：无论数据来自查询还是缓存，「已连接」成立。
            return !isInverted
        }
        // 空快照有两种可能，必须分开：
        //  - 查询**确定**为空（STRONG）：真的没连，「未连接」成立；
        //  - 查询 UNKNOWN / 弱空：不知道，两个极性都不成立。
        val certain = when (query) {
            is QueryResult.Unknown -> false
            is QueryResult.Known -> query.snapshot.isEmpty() &&
                    query.confidence == Confidence.STRONG
        }
        return certain && isInverted
    }

    /**
     * 是否有任意设备处于连接状态。
     *
     * 与 [resolve] 不同，这里保留三态语义：UNKNOWN 时回退缓存；
     * **查询确定且为空 → false（不读缓存）**。
     */
    fun isAnyConnected(
        query: QueryResult,
        cachedNames: Set<String>,
        cachedAddresses: Set<String>
    ): Boolean {
        return resolve(query, cachedNames, cachedAddresses).isNotEmpty()
    }

    /** 两态兼容入口。 */
    fun isAnyConnected(
        queryResult: Snapshot?,
        cachedNames: Set<String>,
        cachedAddresses: Set<String>
    ): Boolean {
        return resolve(queryResult, cachedNames, cachedAddresses).isNotEmpty()
    }

    /**
     * 当前连接集合 `snapshot` 里是否有 [target] 这台设备。
     *
     * 匹配口径（原代码在这里错了两处，是「明明连着却判 false」的第二个来源）：
     *  - 名称比较**必须**忽略大小写并去首尾空白：`device.name` 来自对端设备，
     *    与用户手输的文本经常只差大小写；
     *  - MAC 比较**必须**先规范化，不能拿小写去比大写集合。
     */
    fun matches(snapshot: Snapshot, target: String): Boolean {
        val wanted = target.trim()
        if (wanted.isEmpty()) return false
        val wantedMac = normalizeMac(wanted)
        val byName = snapshot.names.any { it.trim().equals(wanted, ignoreCase = true) }
        if (byName) return true
        return snapshot.addresses.any { normalizeMac(it) == wantedMac }
    }

    /**
     * 「当前连接的蓝牙设备名称是 X」的三态版本。
     *
     * 比 [matchesCondition] 多一个必须处理的状态：**连了某台设备，但说不出是哪台**
     * （[Snapshot.connectedHint] 为真但两个集合都空，即 profile 级状态确定连了、
     * 而代理还没就绪拿不到设备）。这时：
     *  - 「是 X」不能成立（身份没确认）；
     *  - 「不是 X」同样不能成立（说不出是谁，就不能断言不是 X）。
     * 两个极性都 false，和 UNKNOWN 一样保守，但语义不同（这里确实连着东西）。
     *
     * @param isInverted 条件是否被反相
     */
    fun matchesNameCondition(
        query: QueryResult,
        isInverted: Boolean,
        target: String,
        cachedNames: Set<String>,
        cachedAddresses: Set<String>
    ): Boolean {
        val snapshot = resolve(query, cachedNames, cachedAddresses)
        if (matches(snapshot, target)) return !isInverted
        // 没匹配上。要判「不是 X」成立，必须同时满足：
        //  1. 查询是确定答案（不是 UNKNOWN）；
        //  2. 身份已经列举出来（不是「连了但说不出是谁」）；
        val identityKnown = snapshot.names.isNotEmpty() || snapshot.addresses.isNotEmpty()
        val certain = when (query) {
            is QueryResult.Unknown -> false
            is QueryResult.Known -> query.confidence == Confidence.STRONG
        }
        return certain && identityKnown && isInverted
    }

    /**
     * MAC 规范化：只留字母数字并转大写。
     *
     * `AA:BB:CC:DD:EE:FF` / `aa-bb-cc-dd-ee-ff` / `aabbccddeeff` 三种写法必须视为同一台。
     */
    fun normalizeMac(value: String): String =
        value.filter { it.isLetterOrDigit() }.uppercase()

    /**
     * 统一的清洗：名称去空白去空串、地址规范化去重，两边都**保持插入顺序**。
     */
    private fun normalize(
        names: Set<String>,
        addresses: Set<String>,
        connectedHint: Boolean
    ): Snapshot {
        val cleanNames = LinkedHashSet<String>(names.size)
        names.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) cleanNames.add(trimmed)
        }
        val cleanAddresses = LinkedHashSet<String>(addresses.size)
        addresses.forEach { raw ->
            val mac = normalizeMac(raw)
            if (mac.isNotEmpty()) cleanAddresses.add(mac)
        }
        return Snapshot(cleanNames, cleanAddresses, connectedHint)
    }

    /**
     * 「已配对设备」列表要不要给 UI 弹选择器。
     *
     * `null`（查不到，通常是缺 `BLUETOOTH_CONNECT`）和空列表（一台都没配对过）
     * **都必须**降级回纯文本输入：前者弹出来会是空列表，后者弹出来也没东西可选。
     * 只有真的拿到至少一台设备才值得弹选择器。
     *
     * 单独抽出来是因为「降级分支写没写」是 2.2.1 唯一的崩溃风险点，值得被测试执行到。
     */
    fun shouldOfferPairedDevicePicker(paired: List<String>?): Boolean {
        return !paired.isNullOrEmpty()
    }

    /**
     * 降级成纯文本输入时的**原因**（2.2.1 修复的关键：降级不许静默）。
     *
     * 修复前用户只看到一个空文本框，无从知道是自己没授权、还是一台都没配对。
     * 这里返回语义枚举而不是字符串，因为本对象必须保持零 Android 依赖
     * （字符串映射在 UI 层做，见 `ArgumentsEditorDialog`）。
     */
    enum class PickerDegradeReason {
        /** 缺运行时权限 `BLUETOOTH_CONNECT`，应该引导用户授权。 */
        PERMISSION_MISSING,

        /** 有权限但平台拒绝（归属校验 / 蓝牙服务不可用 / adapter 缺失）。 */
        PLATFORM_REFUSED,

        /** 权限和平台都正常，只是这台手机一台都没配对过。 */
        NO_BONDED_DEVICE
    }

    /**
     * 判断降级原因。
     *
     * @param paired 已配对列表，`null` = 查不到
     * @param permissionGranted 是否已授予 `BLUETOOTH_CONNECT`
     * @return `null` 表示不需要降级（有列表可弹）
     */
    fun pickerDegradeReason(
        paired: List<String>?,
        permissionGranted: Boolean
    ): PickerDegradeReason? {
        if (!paired.isNullOrEmpty()) return null
        return when {
            !permissionGranted -> PickerDegradeReason.PERMISSION_MISSING
            paired == null -> PickerDegradeReason.PLATFORM_REFUSED
            else -> PickerDegradeReason.NO_BONDED_DEVICE
        }
    }

    /**
     * 给 UI 用的已配对设备列表：稳定排序（保持传入顺序里的去重结果）。
     *
     * 去重按**规范化后的 MAC/名称**比较，避免同一台设备因为大小写差异出现两次。
     */
    fun distinctForPicker(devices: List<String>): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>(devices.size)
        devices.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@forEach
            val key = normalizeMac(trimmed)
            if (seen.add(key)) out.add(trimmed)
        }
        return out
    }
}
