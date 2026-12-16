/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

/**
 * 多指手势的序列化编解码器。
 *
 * ## 格式（DESIGN.md §B.2 定稿）
 *
 * ```
 * serial        := "m1:" + pointerBlock ("|" pointerBlock)*
 * pointerBlock  := hex(downTime) "," hex(upTime) ":" sample (";" sample)*
 * sample        := hex(packed)
 * ```
 *
 * `packed` 的 64 位布局（**与旧格式相反**，别复制粘贴串了）：
 *
 * | 位    | 宽度 | 含义 |
 * |-------|------|------|
 * | 0-15  | 16   | `x` |
 * | 16-31 | 16   | `y` |
 * | 32-63 | 32   | `t`（相对手势起点的 ms） |
 *
 * ## ⚠️ 与旧格式的关键差异
 *
 * | | 旧格式 | 新格式 |
 * |---|---|---|
 * | 前缀 | 无 | `m1:` |
 * | 分隔符 | `;` | `;`（样本间）、`,`（down/up）、`:`（头/体）、`\|`（手指间） |
 * | x 的位置 | **高** 16 位 | **低** 16 位 |
 * | y 的位置 | **低** 16 位 | 次 16 位 |
 * | 第三段 | duration（**增量**，相对上一个点） | t（**绝对**，相对手势起点） |
 * | 手指数 | 1（隐含） | 1..N（显式，`\|` 分隔） |
 * | 结尾 | 以 `;` 结尾 | 无结尾分隔符 |
 *
 * 旧格式的位序来自 `SerializableInputEvent.Point.flatten()`：
 * `x shl 16 or y or (duration shl 32)` —— 即 **x 在高 16 位、y 在低 16 位**。
 * 新格式相反（x 低、y 高），因为前缀已经把两者区分开了，没有冲突的必要
 * （DESIGN.md §B.2 的「为什么不用旧的布局」一段）。
 *
 * ## ⚠️ `pointerId` 不在格式里
 *
 * §B.2 的定稿格式没有 pointerId 字段，所以解码出来的 `pointerId` 用**指针块的下标**
 * 代替（0, 1, 2 ...）。这不是缺陷：§F.4 明确说 pointerId 的分配取决于系统、
 * 不保证「第一根按下的手指 id 是 0」，所以它本来就不是可依赖的语义标识。
 */
object GestureCodec {

    /**
     * 新格式的版本前缀。`m` = multi，`1` = 格式版本 1。
     *
     * 旧格式的 serial 从来不以 `m` 开头（它是纯十六进制数字 + `;`），所以这个前缀
     * 天然不与旧格式歧义 —— `startsWith("m1:")` 就是「这条 serial 是新格式」的零解码判据
     * （DESIGN.md §F.2 的定稿方案 C）。
     */
    const val MULTI_PREFIX = "m1:"

    /** 样本分隔符（新旧格式一致）。 */
    private const val SAMPLE_SEPARATOR = ';'

    /** 手指之间。 */
    private const val POINTER_SEPARATOR = '|'

    /** downTime 与 upTime 之间。 */
    private const val TIME_SEPARATOR = ','

    /** 指针头与采样点之间。 */
    private const val BODY_SEPARATOR = ':'

    private const val MASK16 = 0xFFFFL
    private const val MASK32 = 0xFFFFFFFFL

    private val HEX_DIGITS = "0123456789abcdefABCDEF".toSet()

    // ------------------------------------------------------------------ 打包

    /**
     * 打包一个采样点（**新格式位序：x 低位**）。
     *
     * `packSample(x, y, t) = (x and 0xFFFF) or ((y and 0xFFFF) shl 16) or ((t and 0xFFFFFFFFL) shl 32)`
     *
     * ⚠️ **用 `Long.toHexString` 而不是 `toString(16)`**（DESIGN.md §B.2 的片段用的是
     * `toString(16)`，那是个 bug）：
     * `t` 占 32..63 位，所以 `t >= 0x80000000` 时 composed 是**负数**，
     * `toString(16)` 会输出 `"-1"` 这种带负号的东西 —— 那既不是合法十六进制
     * （破坏「serial 只含 `[0-9a-fm:;,|]`」这条硬约束），也解不回来。
     * `Long.toHexString` 永远输出无符号十六进制（无前导 0），与旧的
     * `toString(16)` 在非负数上**逐字节相同**，所以旧格式输出不受影响。
     */
    fun packSample(x: Int, y: Int, t: Long): String {
        val composed = (x.toLong() and MASK16) or
                ((y.toLong() and MASK16) shl 16) or
                ((t and MASK32) shl 32)
        return java.lang.Long.toHexString(composed)
    }

    /**
     * 旧格式打包：**x 在高 16 位、y 在低 16 位**、duration 在高 32 位。
     *
     * ⚠️ 与 [packSample] 的位序相反（这是刻意的，见类注释）。
     */
    fun packLegacy(x: Int, y: Int, duration: Long): String {
        val composed = ((x.toLong() and MASK16) shl 16) or
                (y.toLong() and MASK16) or
                (duration shl 32)
        return java.lang.Long.toHexString(composed)
    }

    /**
     * 解析一个十六进制 token → 64 位**无符号**位模式（以有符号 long 承载）。
     *
     * ⚠️ 不用 `String.toLong(16)`：它在值超过 `Long.MAX_VALUE` 时抛
     * `NumberFormatException`（16 位十六进制的最高位为 1 就会超），
     * 于是 `packSample` 能产出的 `"ffffffffffffffff"` 反而解不回来。
     * `parseUnsignedLong` 接受完整的 16 位十六进制。
     */
    private fun parseHex(token: String): Long? {
        if (!isHex(token)) return null
        return try {
            java.lang.Long.parseUnsignedLong(token, 16)
        } catch (e: NumberFormatException) {
            null
        }
    }

    // ------------------------------------------------------------------ 解包

    /**
     * 解包一个采样点 → `x to y to t`（**新格式位序：x 低位**）。
     */
    fun unpackSample(token: String): Triple<Int, Int, Long> {
        val composed = requireNotNull(parseHex(token)) { "not a hex sample token: $token" }
        val x = (composed ushr 0 and MASK16).toInt()
        val y = (composed ushr 16 and MASK16).toInt()
        val t = composed ushr 32
        return Triple(x, y, t)
    }

    /**
     * 解包一个旧格式样本 → `x to y to duration`。
     *
     * ⚠️ 旧格式 **x 在高 16 位、y 在低 16 位**（与 [unpackSample] 相反）。
     */
    fun unpackLegacy(token: String): Triple<Int, Int, Long> {
        val composed = requireNotNull(parseHex(token)) { "not a hex sample token: $token" }
        val x = (composed ushr 16 and MASK16).toInt()
        val y = (composed ushr 0 and MASK16).toInt()
        val duration = composed ushr 32
        return Triple(x, y, duration)
    }

    // ------------------------------------------------------------------ 新格式

    /**
     * 编码成新格式的 `serial`。
     *
     * 输出的字符集被严格限制在 `[0-9a-f]` + `m` + `1` + `:` + `,` + `;` + `|`。
     *
     * `upTime == null`（手指仍在进行中）编码成**空字符串** —— 头部变成 `down,`。
     * 这样「空」和「0」不冲突：0 是一个合法的 upTime。
     *
     * @throws IllegalArgumentException 当手势为空，或某根手指没有采样点时
     */
    fun encode(gesture: MultiTouchGesture): String {
        require(gesture.pointers.isNotEmpty()) { "cannot encode an empty gesture" }
        val blocks = ArrayList<String>(gesture.pointers.size)
        for (track in gesture.pointers) {
            require(track.samples.isNotEmpty()) {
                "pointer ${track.pointerId} has no samples"
            }
            val body = track.samples.joinToString(SAMPLE_SEPARATOR.toString()) {
                packSample(it.x, it.y, it.t)
            }
            val head = java.lang.Long.toHexString(track.downTime) + TIME_SEPARATOR +
                    (track.upTime?.let { java.lang.Long.toHexString(it) } ?: "")
            blocks.add(head + BODY_SEPARATOR + body)
        }
        return MULTI_PREFIX + blocks.joinToString(POINTER_SEPARATOR.toString())
    }

    /**
     * 解码新格式的 `serial` → 模型。
     *
     * 宽容策略（坏数据不该让整个任务导入失败）：
     * - 空的指针块 / 空的样本列表 → 该指针被跳过
     * - 单个样本 token 不是合法十六进制 → 该样本被跳过，其余样本照常解码
     * - 头部不是 `down,up` → 该指针块被跳过
     *
     * ⚠️ 解码出来的 `pointerId` = 指针块下标（格式里没有 pointerId，见类注释）。
     *
     * @throws IllegalArgumentException 当 [serial] 不是新格式（没有 `m1:` 前缀）时
     */
    fun decode(serial: String): MultiTouchGesture {
        require(isMultiFormat(serial)) {
            "not a multi-touch serial: ${serial.take(16)}"
        }
        val pointers = ArrayList<PointerTrack>()
        val body = serial.substring(MULTI_PREFIX.length)
        for ((index, block) in body.split(POINTER_SEPARATOR).withIndex()) {
            val track = decodePointerBlock(block, index) ?: continue
            pointers.add(track)
        }
        return MultiTouchGesture(pointers)
    }

    private fun decodePointerBlock(block: String, index: Int): PointerTrack? {
        val headEnd = block.indexOf(BODY_SEPARATOR)
        if (headEnd < 0) return null
        val head = block.substring(0, headEnd)
        val body = block.substring(headEnd + 1)
        val timeParts = head.split(TIME_SEPARATOR)
        if (timeParts.size != 2) return null
        val downTime = parseHex(timeParts[0]) ?: return null
        // An empty upTime means "still down" -> null.
        val upTimeText = timeParts[1]
        val upTime = if (upTimeText.isEmpty()) null else parseHex(upTimeText)
        if (upTimeText.isNotEmpty() && upTime == null) return null
        val samples = ArrayList<Sample>()
        for (token in body.split(SAMPLE_SEPARATOR)) {
            if (token.isEmpty()) continue
            val (x, y, t) = unpackSampleOrNull(token) ?: continue
            samples.add(Sample(x, y, t))
        }
        if (samples.isEmpty()) return null
        return PointerTrack(
            pointerId = index,
            downTime = downTime,
            upTime = upTime,
            samples = samples,
        )
    }

    private fun unpackSampleOrNull(token: String): Triple<Int, Int, Long>? {
        val composed = parseHex(token) ?: return null
        val x = (composed ushr 0 and MASK16).toInt()
        val y = (composed ushr 16 and MASK16).toInt()
        val t = composed ushr 32
        return Triple(x, y, t)
    }

    private fun isHex(token: String): Boolean =
        token.isNotEmpty() && token.all { it in HEX_DIGITS }

    /**
     * 这条 serial 是不是新格式？零解码判据（DESIGN.md §F.2）。
     */
    fun isMultiFormat(serial: String): Boolean = serial.startsWith(MULTI_PREFIX)

    /**
     * 这条 serial 是不是**多指**手势？零解码判据：数一下指针块的数量
     * （DESIGN.md §F.2 的 `isMultiPointerSerial`）。
     */
    fun isMultiPointerSerial(serial: String): Boolean {
        if (!isMultiFormat(serial)) return false
        return serial.substringAfter(MULTI_PREFIX).count { it == POINTER_SEPARATOR } >= 1
    }

    // ------------------------------------------------------------------ 旧格式迁移

    /**
     * 旧格式 → 新模型（**旧任务生命线**，DESIGN.md §B.3）。
     *
     * 旧格式的 `serial` 是 `;` 分隔的十六进制，每项 = `x(16) | y(16) | duration(32)`，
     * 且**首项 = DOWN 点（duration 恒为 0）**，后续每项 = 一个 move 的终点，
     * 其 duration 是**相对上一个点的增量**。
     *
     * 迁移规则（定稿）：
     * 1. `samples` 的 t 用**统一时间轴**：首项 t = 0，之后每项 t += 该项的 duration。
     * 2. `downTime` = **0**。理由：旧格式根本没有「这根手指何时按下」的概念 ——
     *    旧格式只表达一条手指的轨迹，DOWN 时刻就是轨迹的起点，所以 t = 0 既是
     *    「手势起点」也是「手指按下时刻」，两者重合，downTime 必须取 0 才能自洽。
     * 3. `upTime` = **末项的 t**（手势总时长）。旧版 `PointerGesture.duration()`
     *    （= 各项 duration 之和）正好等于这个 upTime → 迁移无损。
     * 4. `pointerId` = 0（旧格式只有一根手指）。
     * 5. 停顿（pause）**不区分**：旧格式把 pause 写成「与上一个点同坐标 + 非零 duration」
     *    的一项，统一时间轴天然表达「在 t1 到 t2 之间停在 (x,y)」（§B.3 的确认段）。
     *
     * ⚠️ 这里的 `downTime`/`upTime` 是**手势内部时间轴**，与
     * `SerializableInputEvent.delay`（与上一道手势的间隔）是两套语义，不要混（§C.4）。
     *
     * @param serial 旧格式的 serial
     * @return 迁移后的手势；旧 serial 为空或全是非法 token 时，返回一个 pointers 为空的
     *   [MultiTouchGesture]（**不抛异常**）。
     */
    fun decodeLegacy(serial: String): MultiTouchGesture {
        val samples = ArrayList<Sample>()
        var t = 0L
        for (token in serial.split(SAMPLE_SEPARATOR)) {
            if (token.isEmpty()) continue
            val (x, y, duration) = unpackLegacyOrNull(token) ?: continue
            if (samples.isEmpty()) {
                // 首项是 DOWN 点本身（duration 恒为 0）
                samples.add(Sample(x, y, 0))
            } else {
                t += duration
                samples.add(Sample(x, y, t))
            }
        }
        if (samples.isEmpty()) return MultiTouchGesture(emptyList())
        val track = PointerTrack(
            pointerId = 0,
            downTime = 0,
            upTime = samples.last().t,
            samples = samples,
        )
        return MultiTouchGesture(listOf(track))
    }

    private fun unpackLegacyOrNull(token: String): Triple<Int, Int, Long>? {
        val composed = parseHex(token) ?: return null
        val x = (composed ushr 16 and MASK16).toInt()
        val y = (composed ushr 0 and MASK16).toInt()
        val duration = composed ushr 32
        return Triple(x, y, duration)
    }

    /**
     * 任意格式 → 模型：新格式直接解码，旧格式走迁移。
     *
     * 这是**唯一**的入口，调用方不需要自己判断格式。
     */
    fun decodeAny(serial: String): MultiTouchGesture {
        return if (isMultiFormat(serial)) decode(serial) else decodeLegacy(serial)
    }

    // ------------------------------------------------------------------ 降级编码

    /**
     * 新模型 → 旧格式（**降级**，导出时用；DESIGN.md §B.4 / §F.4）。
     *
     * 只支持单指。多指调用时取**生命周期最长**的那根（并列取 downTime 更早的），
     * 与 DESIGN.md §F.4 的定稿降级规则一致。
     *
     * 输出与旧版 `flattenToString()` **逐字节对齐**：
     * - 每项 = `x shl 16 or y or (dur shl 32)`，**x 在高 16 位**
     * - 首项 duration 恒为 0（对齐 `PointerGesture` 构造时的
     *   `addFirst(PointerPauseAction(startPoint, 0))`）
     * - **每项后面都跟一个 `;`**（旧版也是这样，所以旧 serial 以 `;` 结尾）
     */
    fun encodeLegacy(gesture: MultiTouchGesture): String {
        val track = pickLongestLivedPointer(gesture.pointers) ?: return ""
        return encodeLegacy(track)
    }

    /**
     * 单指 → 旧格式（DESIGN.md §B.4 的 `encodeLegacy(track)`）。
     *
     * @throws IllegalArgumentException 当该手指没有采样点时
     */
    fun encodeLegacy(track: PointerTrack): String {
        require(track.samples.isNotEmpty()) { "pointer ${track.pointerId} has no samples" }
        return buildString {
            var previousT = track.samples.first().t
            append(packLegacy(track.samples.first().x, track.samples.first().y, 0))
            append(SAMPLE_SEPARATOR)
            for (sample in track.samples.drop(1)) {
                append(packLegacy(sample.x, sample.y, sample.t - previousT))
                append(SAMPLE_SEPARATOR)
                previousT = sample.t
            }
        }
    }

    /**
     * 选「生命周期最长」的那根手指；并列时取 downTime 更早的。
     *
     * 语义稳定的判据（DESIGN.md §F.4）：`pointerId` 的分配取决于系统，不保证
     * 「第一根按下的手指 id 是 0」，所以不能用 pointerId 排序。
     */
    fun pickLongestLivedPointer(pointers: List<PointerTrack>): PointerTrack? {
        return pointers.maxWithOrNull(
            compareBy<PointerTrack> { it.lifetime }.thenBy { -it.downTime }
        )
    }
}
