/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.Point
import android.media.AudioManager
import android.view.KeyEvent
import androidx.test.uiautomator.PointerGesture
import kotlinx.coroutines.delay as delayCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import top.xjunz.shared.utils.illegalArgument
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.service.uiAutomation
import top.xjunz.tasker.service.uiAutomatorBridge
import top.xjunz.tasker.task.gesture.capture.CapturedGesture
import top.xjunz.tasker.task.gesture.capture.CapturedGestureCodec
import top.xjunz.tasker.task.gesture.multitouch.GestureCodec
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.PointerTrack

/**
 * @author xjunz 2023/02/17
 */
@Serializable
class SerializableInputEvent(
    @SerialName("t")
    val type: Int = INPUT_TYPE_MOTIONS,
    /**
     * The event serial.
     *
     * ## Two encodings live in this one string
     *
     * | 编码 | 形状 | 谁来写 |
     * |---|---|---|
     * | 旧格式（1.6.9.24 起未变） | `;` 分隔的十六进制，每项 = `x(16) \| y(16) \| duration(32)`，**以 `;` 结尾** | 单指手势 |
     * | 新格式 `m1:` | `m1:` + 指针块（`\|` 分隔），见 [GestureCodec] | **同时 ≥ 2 指**的手势 |
     *
     * 两者用 `startsWith("m1:")` 就能**零解码**区分（旧格式是纯十六进制 + `;`，
     * 不以 `m` 开头）。这也是唯一允许的区分方式 —— 绝不能新增 JSON 字段或新的
     * `type` 值（DESIGN.md §B.2：旧版读到未知字段会直接导入失败）。
     */
    @SerialName("s")
    val serial: String,
    /**
     * A user readable label.
     */
    @SerialName("l")
    var label: String? = null
) {

    /**
     * Start delay.
     *
     * ## ⚠️ 从 1.6.9.24 的「急切」改成「惰性」（阶段 3）
     *
     * 原实现是：
     *
     * ```kotlin
     * set(value) {
     *     field = value
     *     getGesture().setDelay(value)   // ← 立即解析 serial
     * }
     * ```
     *
     * 只要给 `delay` 赋值就**立刻**解析 `serial`。而 `serial` 可能是一条 `m1:`
     * 多指 serial（含 `m`、`:`、`,`、`|`），旧解析器会在它上面抛
     * `NumberFormatException`（DESIGN.md §H 的 R3）。
     *
     * 现在只有在**这条手势的 `PointerGesture` 已经存在**时才把 delay 顺手同步过去；
     * 不存在就只记字段值，由 [getGesture] 在构造时使用。于是赋值永不触发解析，
     * 「读任务 → 给 delay 赋值」这条链在 `m1:` 上不再可能抛异常。
     *
     * 行为等价性：deserialization 用合成构造器的 `putfield` 绕过 setter（阶段 1 实测），
     * 而运行期赋值（`wrap()`、展示面板改延时）两种情况最终读到的 delay 值相同 ——
     * 唯一差别是「解析被推迟到真正需要 gesture 的时候」，而那正是我们想要的。
     */
    @SerialName("d")
    var delay: Long = 0
        set(value) {
            if (field == value) return
            field = value
            // Lazy: 只有已经解析过的 gesture 才需要同步 delay。绝不在这里解析 serial。
            gesture?.setDelay(value)
        }

    companion object {

        const val INPUT_TYPE_MOTIONS = 0
        const val INPUT_TYPE_KEY = 1

        private const val MOTION_FLATTEN_SEPARATOR = ';'

        fun wrap(gesture: PointerGesture, label: String? = null): SerializableInputEvent {
            val instance = SerializableInputEvent(
                INPUT_TYPE_MOTIONS, gesture.flattenToString(), label
            )
            instance.delay = gesture.delay()
            instance.gesture = gesture
            return instance
        }

        /**
         * 用**采集结果**造事件（阶段 3 的落盘入口）。
         *
         * ## 单指 / 多指的分岔就是这一行
         *
         * - `captured == null`，或采集结果**不是同时多指**（`isMultiPointerGesture`
         *   为 false，含「两指接力」这种不重叠的）→ 走**旧格式**，与 1.6.9.24
         *   逐字节相同（硬约束 2 的落点）。
         * - 真正同时多指 → `m1:`，由阶段 1 定稿的 [GestureCodec.encode] 产出。
         *
         * @param legacyGesture 主指的旧格式手势（`GestureRecorder.onGestureEnded` 给的），
         *   单指路径直接用它，保证字节不变
         */
        fun wrap(
            legacyGesture: PointerGesture,
            captured: CapturedGesture?,
            label: String? = null,
        ): SerializableInputEvent {
            if (captured == null || !captured.isMultiPointerGesture) {
                return wrap(legacyGesture, label)
            }
            val instance = SerializableInputEvent(
                INPUT_TYPE_MOTIONS, CapturedGestureCodec.encodeMulti(captured), label
            )
            instance.delay = legacyGesture.delay()
            return instance
        }

        fun wrap(keyCode: Int, delay: Long = 0): SerializableInputEvent {
            val instance = SerializableInputEvent(INPUT_TYPE_KEY, keyCode.toString())
            instance.delay = delay
            return instance
        }

        private fun Point.flatten(duration: Long): String {
            return (x.toLong() shl 16 or y.toLong() or (duration shl 32)).toString(16)
        }

        private fun PointerGesture.flattenToString() = buildString {
            var point: Point
            actions.forEach {
                point = if (isEmpty()) it.start else it.end
                append(point.flatten(it.duration)).append(MOTION_FLATTEN_SEPARATOR)
            }
        }
    }

    @Transient
    private var gesture: PointerGesture? = null

    /**
     * 多指解码结果的缓存（`m1:` serial 才有）。
     */
    @Transient
    private var multiGesture: MultiTouchGesture? = null

    /**
     * 这条 serial 是不是**多指**新格式？
     *
     * 零解码判据（DESIGN.md §F.2）：`m1:` 前缀 **且** 至少一个 `|`（≥ 2 个指针块）。
     * 只判前缀不够 —— 单指的 `m1:` serial 是合法的，但它应该走单指路径。
     */
    fun isMultiPointer(): Boolean =
        type == INPUT_TYPE_MOTIONS && GestureCodec.isMultiPointerSerial(serial)

    /**
     * 同一条事件、但把 start delay 清零的副本（等价于 `PointerGesture.noDelay()`）。
     *
     * 自检回放的语义是「只回放手势本身，不重放用户的犹豫」（`InspectorViewOverlay`
     * 的 `noDelay()` 注释）。`m1:` 事件没有 `PointerGesture` 可 `noDelay()`，所以从
     * **serial 层面**清零：serial 原样保留，多指信息一字不丢。
     */
    fun noDelayCopy(): SerializableInputEvent =
        SerializableInputEvent(type, serial, label)

    /**
     * 这条 serial 是不是新格式（不论几指）？
     */
    fun isMultiFormat(): Boolean =
        type == INPUT_TYPE_MOTIONS && GestureCodec.isMultiFormat(serial)

    /**
     * 多指路径的解析结果；单指 / 按键事件返回 `null`。
     *
     * `null` 的语义是「走 1.6.9.24 的旧路径」，这是单指零回归的**唯一**判据：
     * 只要不是「`m1:` 且至少两指」，`execute()` 绝不会进多指分支。
     */
    fun getMultiTouchGesture(): MultiTouchGesture? {
        if (!isMultiPointer()) return null
        multiGesture?.let { return it }
        val decoded = GestureCodec.decodeAny(serial)
        return if (decoded.pointers.size > 1) {
            decoded.also { multiGesture = it }
        } else {
            null
        }
    }

    /**
     * The primary pointer of this event, as a legacy [PointerGesture].
     *
     * ## 为什么 `m1:` 也能返回它（而不是抛异常）
     *
     * 1.6.9.24 的实现是「整串按十六进制解析」（`it.toLong(16)`），遇到 `m1:` 会抛
     * `NumberFormatException`。那是**旧版**读新格式时的已知失败点（DESIGN.md §B.1），
     * 但**新版自己**绝不能继续保留它 —— 否则「录一条多指手势 → 展示面板要显示它的
     * 时长/延时 → 崩」。
     *
     * 所以新格式在这里被解码成**生命周期最长**的那根手指（DESIGN.md §F.4 定稿的
     * 降级规则），足够让预览、时长显示、以及任何走旧路径的调用方工作。
     */
    fun getGesture(): PointerGesture {
        gesture?.let { return it }
        if (GestureCodec.isMultiFormat(serial)) {
            return buildPrimaryPointerGesture().also { gesture = it }
        }
        serial.splitToSequence(MOTION_FLATTEN_SEPARATOR).filter { it.isNotEmpty() }.forEach {
            // 旧格式：纯十六进制。若被手工改坏（既不是 m1: 也不是合法十六进制），
            // 逐个 token 跳过而不是让整条事件炸掉 —— 「读任务不崩」是硬约束。
            val composed = it.toLongOrNull(16) ?: return@forEach
            val x = composed ushr 16 and 0xFFFF
            val y = composed and 0xFFFF
            with(gesture) {
                if (this == null) {
                    gesture = PointerGesture(Point(x.toInt(), y.toInt()), delay)
                } else {
                    moveWithDuration(Point(x.toInt(), y.toInt()), composed ushr 32)
                }
            }
        }
        return requireNotNull(gesture)
    }

    /**
     * `m1:` serial → 主指的旧格式 [PointerGesture]（取生命周期最长的那根）。
     *
     * 没有任何指针（坏 serial）时返回一个零时长的点，而不是抛异常。
     */
    private fun buildPrimaryPointerGesture(): PointerGesture {
        val decoded = GestureCodec.decodeAny(serial)
        val track = GestureCodec.pickLongestLivedPointer(decoded.pointers)
            ?: return PointerGesture(Point(0, 0), delay)
        return track.toPrimaryPointerGesture(delay)
    }

    private fun PointerTrack.toPrimaryPointerGesture(initialDelay: Long): PointerGesture {
        val samples = this.samples
        if (samples.isEmpty()) {
            return PointerGesture(Point(0, 0), initialDelay)
        }
        val result = PointerGesture(Point(samples.first().x, samples.first().y), initialDelay)
        var previousT = samples.first().t
        for (index in 1 until samples.size) {
            val sample = samples[index]
            val duration = (sample.t - previousT).coerceAtLeast(0L)
            previousT = sample.t
            if (sample.x == samples[index - 1].x && sample.y == samples[index - 1].y) {
                // 新旧格式都表达不了「停顿」，同坐标 = 原地不动。用 pause 还原语义
                // （回放时 `GestureGenerator.buildStrokeSegments` 靠 start === end 认它）。
                result.pause(duration)
            } else {
                result.moveWithDuration(Point(sample.x, sample.y), duration)
            }
        }
        return result
    }

    /**
     * 按键事件的 keyCode。
     *
     * ⚠️ `serial.toInt()` 只对按键事件成立。手势事件若被误传进来（例如任务文件被
     * 手工改坏成 `t=1` + `m1:` serial），必须给出**明确的**错误而不是
     * `NumberFormatException` —— 后者会被上层当成「解析器崩了」，前者是「这条事件
     * 的类型与 serial 不匹配」。
     */
    fun getKeyCode(): Int {
        check(type == INPUT_TYPE_KEY) { "not a key event: type=$type" }
        return serial.toIntOrNull() ?: illegalArgument("keyCode", serial)
    }

    suspend fun execute(): Boolean {
        val successful = if (type == INPUT_TYPE_MOTIONS) {
            executeMotion()
        } else {
            delayCoroutine(delay)
            executeKeyCode(getKeyCode())
        }
        if (!successful) return false
        return true
    }

    /**
     * 手势回放：**单指走旧路，多指走新路**。
     *
     * 单指分支一字未改（`getGesture()` + `performSinglePointerGesture`），所以
     * 1.6.9.24 的回放行为、时长、stroke 数与之一致。
     */
    private suspend fun executeMotion(): Boolean {
        val multi = getMultiTouchGesture()
        if (multi != null) {
            // 事件之间的间隔与单指路径同口径（`performSinglePointerGesture` 内部也是
            // 先 `delay(gesture.delay())`）。
            delayCoroutine(delay)
            return uiAutomatorBridge.gestureController.performMultiPointerGesture(multi)
        }
        return uiAutomatorBridge.gestureController.performSinglePointerGesture(getGesture())
    }

    @SuppressLint("GestureBackNavigation")
    private fun executeKeyCode(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK -> uiAutomation.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_BACK
            )
            KeyEvent.KEYCODE_HOME -> uiAutomation.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_HOME
            )
            KeyEvent.KEYCODE_APP_SWITCH -> uiAutomation.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_RECENTS
            )
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (isAppProcess) {
                    ContextBridge.getContext().getSystemService(AudioManager::class.java)
                        .adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    true
                } else {
                    uiAutomation.injectInputEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, keyCode), true
                    ) && uiAutomation.injectInputEvent(
                        KeyEvent(KeyEvent.ACTION_UP, keyCode), true
                    )
                }
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (isAppProcess) {
                    ContextBridge.getContext().getSystemService(AudioManager::class.java)
                        .adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    true
                } else {
                    uiAutomation.injectInputEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, keyCode), true
                    ) && uiAutomation.injectInputEvent(
                        KeyEvent(KeyEvent.ACTION_UP, keyCode), true
                    )
                }
            }
            else -> illegalArgument("keyCode", keyCode)
        }
    }
}
