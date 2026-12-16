/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.TaskScopedMemory
import top.xjunz.tasker.task.event.SystemEventDispatcher

/**
 * 「当电池电量变化时」 — matches a battery-level change, keeping the level in the result slot
 * that the `变化方向` argument selects.
 *
 * The closed-source original is an event filter with **two** value arguments, recovered from the
 * released dex (`ma/q.batteryCapacityChanged` and its title describer `ma/f.c`):
 *
 *  * `0` — 电池电量 (`INT`, percent)
 *  * `1` — 变化方向 (`change_direction`), values `battery_capacity_change_directions`:
 *    `0` 任意 / `1` 电量上升 / `2` 电量下降
 *
 * It declares **three** results (任意 / 上升到 / 下降到), all named 当前电量. The direction
 * argument therefore does not compare anything at run time — it only tells the editor which of
 * the three result slots to describe. This is exactly what the user's screenshot shows as
 * "三个选项": the picker is 变化方向, not a `<` / `>` / `=` operator.
 *
 * Argument indices are honoured verbatim because an imported `.xtsk` carries
 * `{"0": "<level>", "1": "<direction>"}`; reading a different index would silently match the
 * wrong number. Every read is defensive: an old task may store only the level, and a reference
 * argument may resolve to a non-Int, so a missing/invalid direction degrades to 任意 instead of
 * throwing "Argument 1 is not specified!" out of [getArgument].
 *
 * @author chenyubo10665 2026/11/29
 */
class BatteryCapacityChangedFilter : Applet() {

    /**
     * The original option has no `not_` counterpart; inverting an event gate would additionally
     * run the task on every *other* event type, so this must never be invertible.
     */
    override var isInvertible = false

    /**
     * A battery change is a real event gate: a task that fails here did not trigger, and the
     * scheduler may therefore scope it to [Event.EVENT_ON_BATTERY_CHANGED] alone instead of
     * waking it for every unrelated event (see `collectRequiredEventTypes`).
     */
    override val isEventGate: Boolean get() = true

    /**
     * Scope the task to battery changes only.
     *
     * Without this the scheduler abandons event-type filtering for the whole task and wakes it for
     * every content change, tick and notification, each of which then fails at this gate.
     */
    override val declaredEventType: Int get() = Event.EVENT_ON_BATTERY_CHANGED

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val hit = runtime.events?.find {
            it.type == Event.EVENT_ON_BATTERY_CHANGED
        } ?: return AppletResult.EMPTY_FAILURE
        val level = runCatching {
            hit.getExtra<Int>(SystemEventDispatcher.EXTRA_BATTERY_LEVEL)
        }.getOrNull() ?: return AppletResult.EMPTY_FAILURE

        // Direction: 0 任意 / 1 上升 / 2 下降. A missing or invalid value degrades to 任意 rather
        // than throwing (old tasks stored only the level; a reference argument may not be an Int).
        val direction = parseDirection(runCatching { getArgument(1, runtime) }.getOrNull())

        // Target percentage. Absent/invalid means "do not constrain the level" — a task that only
        // selected a direction keeps working instead of never matching.
        val configuredLevel = runCatching { getArgument(0, runtime) }.getOrNull()
        val targetLevel = parseLevel(configuredLevel)
        if (targetLevel != null && level != targetLevel) return AppletResult.EMPTY_FAILURE

        // Direction compares this change against the previous level. The dispatcher only emits
        // this event when the level actually changed and carries just the new value, so the
        // previous one comes from the event's own "from" extra when present, and otherwise from
        // this task's memory of the last level it saw.
        val changed = resolveChange(runtime, hit, level)
        when (direction) {
            DIRECTION_UP -> if (changed != null && level <= changed) return AppletResult.EMPTY_FAILURE
            DIRECTION_DOWN -> if (changed != null && level >= changed) return AppletResult.EMPTY_FAILURE
        }
        return AppletResult.succeeded(level)
    }

    /**
     * The level this change started from.
     *
     * Preference order:
     *  1. the value the dispatcher carried, if a future platform/ROM starts supplying it
     *     ([SystemEventDispatcher.EXTRA_BATTERY_PREVIOUS_LEVEL]);
     *  2. otherwise the last level this task observed ([TaskScopedMemory], released with the task).
     *
     * `null` means unknown, and an unknown previous level cannot contradict either direction, so
     * the verdict falls through to "matches" rather than guessing.
     */
    private fun resolveChange(runtime: TaskRuntime, event: Event, level: Int): Int? {
        val fromEvent = runCatching {
            event.getExtra<Int>(SystemEventDispatcher.EXTRA_BATTERY_PREVIOUS_LEVEL)
        }.getOrNull()
        val remembered = TaskScopedMemory.slot(runtime, LAST_LEVEL_SLOT) { LastBatteryLevel() }
        val previous = fromEvent ?: remembered.value
        remembered.value = level
        return previous
    }

    companion object {

        /** `battery_capacity_change_directions[0]` — 任意. */
        const val DIRECTION_ARBITRARY = 0

        /** `battery_capacity_change_directions[1]` — 电量上升. */
        const val DIRECTION_UP = 1

        /** `battery_capacity_change_directions[2]` — 电量下降. */
        const val DIRECTION_DOWN = 2

        /** Task-registry slot for the last observed level. */
        private const val LAST_LEVEL_SLOT = 0x4241_5454 // "BATT"

        /** Holds the last level this task saw; the mutable holder keeps the slot stable. */
        internal class LastBatteryLevel {
            var value: Int? = null
        }

        /**
         * Resolve a raw argument value (`Int`, any [Number], or a numeric string as older builds
         * serialized it) into a direction constant. Anything unexpected degrades to 任意 so a
         * damaged task still runs instead of failing the whole rule.
         */
        fun parseDirection(raw: Any?): Int {
            val value = when (raw) {
                is Int -> raw
                is Number -> raw.toInt()
                is String -> raw.trim().toIntOrNull()
                else -> null
            }
            return when (value) {
                DIRECTION_UP, DIRECTION_DOWN -> value
                else -> DIRECTION_ARBITRARY
            }
        }

        /**
         * Resolve the configured target percentage, or `null` when it is absent/unusable.
         *
         * `null` means "any level", which is what a task that never set the argument wants. A
         * value outside `0..100` is treated the same way: it can never equal a real battery level,
         * so honouring it literally would make the rule silently never fire.
         */
        fun parseLevel(raw: Any?): Int? {
            val value = when (raw) {
                is Int -> raw
                is Number -> raw.toInt()
                is String -> raw.trim().toIntOrNull()
                else -> null
            } ?: return null
            return value.takeIf { it in 0..100 }
        }
    }
}
