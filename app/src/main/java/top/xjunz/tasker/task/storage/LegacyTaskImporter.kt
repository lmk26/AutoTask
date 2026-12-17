/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.storage

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.engine.applet.base.ControlFlow
import top.xjunz.tasker.engine.dto.AppletChecksum.calculateChecksum
import top.xjunz.tasker.engine.dto.XTaskDTO
import top.xjunz.tasker.engine.dto.XTaskJson
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.task.applet.option.AppletOptionFactory

/**
 * Converts task JSON written by the original (closed-source) app into something this build can
 * load.
 *
 * Both builds share the applet id scheme `registryId shl 16 or (fieldName.hashCode() and 0xFFFF)`.
 * Because the applet id is derived from the Kotlin property name, *renaming a property silently
 * changes its id*, and moving an applet to another registry changes the high bits. Both happened
 * between the two branches, which is why importing the original app's `.xtsk` files used to fail
 * outright: `AppletOptionFactory.createAppletById` does `.first { }` and throws on a missing id.
 *
 * The remap below is therefore *validated, not trusted*: after rewriting an id we ask the factory
 * whether that applet actually exists. Anything that still does not resolve is dropped and
 * reported in the task description, so a converted task never silently differs from the imported
 * one.
 *
 * The work is done on the raw [JsonElement]: the DTO is a "flow of elements" shape, so walking it
 * is trivial, whereas rebuilding the applet object graph by hand would duplicate everything
 * `toXTask` already does.
 *
 * @author chenyubo10665 2026/11/05
 */
object LegacyTaskImporter {

    private const val METADATA = "m"
    private const val FLOW = "f"
    private const val ELEMENTS = "e"
    private const val ID = "id"
    private const val VALUES = "vs"
    private const val REFERENCES = "rfc"
    private const val RELATION = "r"
    private const val INVERTED = "i"
    private const val REL_ANYWAY = 2

    /**
     * Registry moves. The low 16 bits (applet id) are unchanged, so one entry fixes a whole batch.
     *
     * - `0x5A -> 0x5C`: `postNotification`
     * - `0x5B -> 0x52`: `pauseUntilTomorrow`
     * - `0x61 -> 0x5B`: the 16 `op*` app-ops actions
     * - `0x63 -> 0x54`: `makeToast`
     */
    private val MOVED_REGISTRIES = mapOf(
        0x5A to 0x5C,
        0x5B to 0x52,
        0x61 to 0x5B,
        0x63 to 0x54,
    )

    /**
     * Renames that keep the registry but change the applet id (again: id == field name hash).
     *
     * - `0x10/61711` `topActivityMatches` -> `0x10/63350` `topActMatches`
     * - `0x5B/53881` `opQueryApps` -> `0x5B/36910` `opQueryPkgs`
     * - `0x60/31128` original in-current-window UI search -> `0x60/58424` `findUiObjectInCurrentWindow`
     */
    private val RENAMED: Map<Int, Int> = mapOf(
        (0x10 shl 16 or 61711) to (0x10 shl 16 or 63350),
        (0x5B shl 16 or 53881) to (0x5B shl 16 or 36910),
        (0x60 shl 16 or 31128) to (0x60 shl 16 or 58424),
    )

    /**
     * App-ops rules in the original files keep only the target app; the authorization mode is
     * picked by the user afterwards (the original task even says so in its own comment). The
     * engine throws on a missing argument, so default it to [MODE_NOT_MODIFY], which is a
     * literal no-op, and tell the user to choose a mode.
     */
    private const val APP_OPS_REGISTRY = 0x5B
    private const val APP_OPS_MODE_ARG = "1"
    private const val MODE_NOT_MODIFY = "0"

    /** Outcome of converting one task. */
    data class Result(
        val task: XTask?,
        /** Steps that were dropped because this build does not have them (user-facing names). */
        val dropped: List<String>,
        /** Steps that were kept but need the user to finish configuring them. */
        val needsAttention: List<String>,
        /** Non-null when the whole task could not be converted. */
        val failure: String? = null,
    )

    /**
     * @param element the parsed legacy task JSON (a whole `.xtsk` document).
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun convert(element: JsonElement): Result {
        val dropped = mutableListOf<String>()
        val attention = mutableListOf<String>()
        val factory = AppletOptionFactory

        // The document is {"f": <root applet>, "m": <metadata>}. Patch the flow, then put the
        // result back into the document — patching the document itself does nothing, because the
        // top level has no `id`.
        val document = element.jsonObject
        val rootFlow = document[FLOW]?.jsonObject ?: return Result(
            null, emptyList(), emptyList(), "任务文件缺少规则内容（f）"
        )
        val patchedFlow = patchNode(rootFlow, factory, dropped, attention)
        if (patchedFlow == null) {
            val names = dropped.distinct()
            return Result(
                null, names, attention.distinct(),
                "任务内容全部是本版本不支持的步骤：${names.joinToString("、")}"
            )
        }
        val patched = JsonObject(document + (FLOW to patchedFlow))

        val dto = XTaskJson.decodeFromJsonElement<XTaskDTO>(patched)
        dto.metadata.isPreload = false

        // Append the conversion report to the description *before* stamping the checksum,
        // because the checksum covers the description.
        buildNote(dropped, attention)?.let { note ->
            val old = dto.metadata.description
            dto.metadata.description = if (old.isNullOrBlank()) note else "$old\n\n$note"
        }

        stamp(dto)
        return Result(
            dto.toXTask(factory, true), dropped.distinct(), attention.distinct()
        )
    }

    /**
     * Rewrites [dto] in place so that it loads as a *current* task file.
     *
     * `TaskStorage.loadAllTasks` verifies `metadata.checksum` on every file it reads and silently
     * drops the task on a mismatch, so a converted task that kept the original checksum would
     * appear in the import list and then vanish after the next app start.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun stamp(dto: XTaskDTO) {
        dto.metadata.version = BuildConfig.VERSION_CODE
        val checksum = dto.calculateChecksum()
        dto.metadata.checksum = checksum
    }

    /** Rewrites one node; returns `null` when the node (and its subtree) must be dropped. */
    private fun patchNode(
        node: JsonObject,
        factory: AppletOptionFactory,
        dropped: MutableList<String>,
        attention: MutableList<String>,
    ): JsonObject? {
        val rawId = node[ID]?.jsonPrimitive?.int ?: return node

        val targetId = remap(rawId, factory)
        if (targetId == null) {
            dropped.add(friendlyName(rawId))
            return null
        }

        val children = node[ELEMENTS]?.jsonArray
        // Only drop the children that failed, never the container: a rule that lost one step is
        // still a usable rule, and cascading the drop would wipe out siblings that are perfectly
        // convertible (the original "权限控制" task loses 15 of its 16 steps that way).
        val patchedChildren = children?.mapNotNull {
            patchNode(it.jsonObject, factory, dropped, attention)
        }

        val out = LinkedHashMap<String, JsonElement>(node.size + 1)
        for ((key, value) in node) {
            when (key) {
                ID -> out[key] = JsonPrimitive(targetId)
                ELEMENTS -> if (patchedChildren != null) out[key] = JsonArray(patchedChildren)
                else -> out[key] = value
            }
        }

        // Control flows accept exactly one relation: `ControlFlow.relation` is a
        // `check(value == REL_ANYWAY)` setter. Files from the original app leave `r` out on
        // some of those nodes and the DTO default is REL_AND, which the engine rejects with
        // "Check failed" while deserializing.
        if (targetId in ANYWAY_RELATION_IDS) {
            out[RELATION] = JsonPrimitive(REL_ANYWAY)
        }

        // Legacy app-ops rules carry the target app as a reference but no mode value yet.
        if (targetId ushr 16 and 0xFF == APP_OPS_REGISTRY &&
            node[VALUES]?.jsonObject?.containsKey(APP_OPS_MODE_ARG) != true
        ) {
            out[VALUES] = JsonObject(mapOf(APP_OPS_MODE_ARG to JsonPrimitive(MODE_NOT_MODIFY)))
            attention.add("应用权限规则已默认改为「不修改」，请逐条选择授权模式")
        }

        // The original app tolerated the same argument slot being filled by BOTH a literal value
        // and a reference (`vs[k]` + `rfc[k]`), substituting `%s` from the reference. This build
        // rejects that outright ("Value and reference both specified!") and crashes the editor.
        // Keep the value (it carries the `%s` placeholder the user sees) and drop the reference:
        // a lost value turns into an empty notification/toast, which is worse than a placeholder
        // that needs re-binding, and the value is what the task's own comment describes.
        out[VALUES]?.let { rawValues ->
            val refs = out[REFERENCES]?.jsonObject
            if (refs != null) {
                val clashes = rawValues.jsonObject.keys.intersect(refs.keys)
                if (clashes.isNotEmpty()) {
                    out[REFERENCES] = JsonObject(refs.filterKeys { it !in clashes })
                    attention.add("有参数同时设置了固定值和引用，已保留固定值，请确认是否需要改回引用")
                }
            }
        }

        val option = factory.findOptionSafely(targetId)

        // An original rule may be inverted (`i: true`) while the matching option in this build
        // is not invertible; `Applet.isInverted` throws UnsupportedOperationException on that.
        // Drop the flag and warn the user instead of failing the whole task.
        if (out[INVERTED]?.jsonPrimitive?.content == "true" && option?.isInvertible == false) {
            out.remove(INVERTED)
            attention.add("有条件在本版本不支持取反，已重置为正向条件，请检查")
        }

        // The two branches disagree on how many arguments some applets take: the original
        // `postNotification` had three (title / content / an extra id) while ours has two.
        // Deserialization indexes `values` by the new argument count, so a leftover `vs[2]`
        // crashes with ArrayIndexOutOfBounds when the task is opened. Trim the surplus (and any
        // index the new definition does not declare or declares as reference-only) so the payload
        // matches this build.
        out[VALUES]?.let { rawValues ->
            val declared = option?.arguments?.size
            if (declared != null) {
                val trimmed = rawValues.jsonObject.filterKeys { key ->
                    val idx = key.toIntOrNull()
                    idx != null && idx in 0 until declared && !option.arguments[idx].isReferenceOnly
                }.mapValues { (key, value) ->
                    // Collection arguments are stored as a JSON array string. Where this build
                    // expects a single value, unwrap the one-element array instead of handing
                    // the raw `["a"]` text to the editor.
                    val single = option.arguments.getOrNull(key.toIntOrNull() ?: -1)
                    if (single?.isCollection == false) unwrapSingletonArray(value) ?: value else value
                }
                if (trimmed != rawValues.jsonObject) {
                    out[VALUES] = JsonObject(trimmed)
                    attention.add("部分参数已按本版本调整，请检查该步骤的设置")
                }
            }
        }
        return JsonObject(out)
    }

    /**
     * @return the id this build understands, or `null` when there is nothing equivalent here.
     *         The mapping is checked against the real option table, so a wrong guess is dropped
     *         instead of producing an applet that will throw at run time.
     */
    private fun remap(rawId: Int, factory: AppletOptionFactory): Int? {
        if (factory.findOptionSafely(rawId) != null) return rawId

        val registryId = rawId ushr 16 and 0xFF
        val appletId = rawId and 0xFFFF

        RENAMED[rawId]?.let { renamed ->
            if (factory.findOptionSafely(renamed) != null) return renamed
        }
        MOVED_REGISTRIES[registryId]?.let { toRegistry ->
            val moved = toRegistry shl 16 or appletId
            if (factory.findOptionSafely(moved) != null) return moved
        }
        return null
    }

    /**
     * The original applet names are not in our resources (some applets do not exist here at all),
     * so a handful of well-known ids get a readable name. Everything else reports the raw id,
     * which is still enough for the user to know a step went missing.
     *
     * NOTE: 0x10/14312 (`isVisible`) and 0x16/9973 (`optSearchPerformance`) used to be listed
     * here. Both are implemented now and their ids match the original app exactly — both are
     * plain `hashCode() and 0xFFFF` values of the field names, e.g. `"optSearchPerformance"`
     * hashes to 9973 — so they resolve normally and must NOT be skipped. Keeping the field
     * named `optSearchPerformance` in `UiObjectCriterionRegistry` is what makes that id
     * resolve: renaming the field, or dropping the option, would silently make imported tasks
     * lose the "允许优化查找速度" rule.
     */
    private fun friendlyName(rawId: Int): String {
        return when (rawId) {
            (0x0F shl 16 or 36557) -> "电池容量变化提醒"
            (0x63 shl 16 or 54614) -> "弹出权限控制面板"
            else -> "未知步骤(${rawId ushr 16 and 0xFF}/${rawId and 0xFFFF})"
        }
    }

    /**
     * Whether the applet behind [id] is a [top.xjunz.tasker.engine.applet.base.ControlFlow],
     * whose relation setter only accepts `REL_ANYWAY`.
     *
     * Detected through the real applet instance rather than a hard-coded id list: the option
     * table hands us the factory lambda, and yielding from it gives the concrete class.
     */
    /**
     * Applet ids whose relation must be `REL_ANYWAY`, i.e. every applet extending `ControlFlow`.
     *
     * Two groups matter:
     *  - the control flows in registry 0 (`root/when/if/do/preload`),
     *  - the *action* forms of the same flows in registry 0x52 (`ifAction`, `waitUntilAction`,
     *    `waitForFlow`) — these are `If`/`WaitUntil`/`WaitFor` instances too, so they enforce the
     *    same invariant. Easily missed: they look like ordinary actions.
     *
     * Hard-coded rather than derived at run time: probing via `is ControlFlow` gets rewritten by
     * R8, and `AppletOption.yield` goes through a reflective constructor, which R8 can also
     * break. The ids are `fieldName.hashCode()` and renaming one would already invalidate every
     * saved task, so a literal list is the stable option.
     */
    private val ANYWAY_RELATION_IDS = setOf(
        46384, // 0x00 rootFlow
        62344, // 0x00 whenFlow
        44011, // 0x00 ifFlow
        // Note: doFlow (17497) overrides `relation` to REL_AND and MUST NOT be forced to REL_ANYWAY,
        // otherwise `If.staticCheckMyself()` rejects it as ERR_IF_NOT_FOLLOWED_BY_DO.
        46807, // 0x00 preloadFlow
        0x52 shl 16 or 28083, // 0x52 ifAction
        0x52 shl 16 or 30335, // 0x52 waitUntilAction
        0x52 shl 16 or 56930, // 0x52 waitForFlow
    )

    /**
     * Turns `"[\"a\"]"` into `"a"`, for the arguments this build declares as scalar but the
     * original app wrote as a single-element list (it used one collection type for both).
     *
     * @return the unwrapped text, or `null` when [value] is not a one-element JSON array string.
     */
    private fun unwrapSingletonArray(value: JsonElement): JsonElement? {
        val text = (value as? JsonPrimitive)?.takeIf { it.isString == true }?.content ?: return null
        val element = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return null
        val array = element as? JsonArray ?: return null
        val only = array.singleOrNull() as? JsonPrimitive ?: return null
        return only
    }

    private fun buildNote(dropped: List<String>, attention: List<String>): String? {        if (dropped.isEmpty() && attention.isEmpty()) return null
        val parts = mutableListOf<String>()
        val names = dropped.distinct()
        if (names.isNotEmpty()) {
            parts.add("已跳过 ${dropped.size} 个本版本不支持的步骤：${names.joinToString("、")}")
        }
        val fixes = attention.distinct()
        if (fixes.isNotEmpty()) {
            parts.add("需要你确认：${fixes.joinToString("；")}")
        }
        return "（由旧版任务转换）\n" + parts.joinToString("\n")
    }
}
