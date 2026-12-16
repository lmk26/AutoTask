/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import kotlinx.serialization.json.JsonObject
import top.xjunz.tasker.api.ai.mcp.McpTypes.Risk
import top.xjunz.tasker.api.ai.mcp.McpTypes.Tool

/**
 * Holds the tools this session may call.
 *
 * Tools are wired to a [McpAutomationBridge] that knows how to actually touch
 * the device, so this class stays free of Android specifics and is easy to
 * reason about.
 *
 * @author chenyubo10665 2026/11/03
 */
class McpToolRegistry(private val bridge: McpAutomationBridge) {

    private val tools = LinkedHashMap<String, Tool>()

    init {
        registerAll()
    }

    fun descriptors(): List<Tool> = tools.values.toList()

    fun find(name: String): Tool? = tools[name]

    /** Runs [tool] after [args] have been validated. */
    suspend fun invoke(tool: Tool, args: JsonObject): String = tool.handler(args)

    /** Shuts down anything the bridge started for this session. */
    fun close() {
        bridge.close()
    }

    private fun register(
        name: String,
        description: String,
        risk: Risk,
        schema: JsonObject,
        summarize: (JsonObject) -> String? = { null },
        handler: suspend (JsonObject) -> String
    ) {
        tools[name] = Tool(name, description, risk, schema, summarize = summarize, handler = handler)
    }

    private fun registerAll() {
        val T = McpTypes

        // ---- observation (read-only, auto-approved) ----

        register(
            "get_screen_info",
            "获取当前屏幕信息：分辨率、当前前台应用、无障碍服务是否就绪。" +
                "在执行任何点击前调用它来确认坐标系。",
            Risk.SAFE,
            T.objectSchema(emptyMap())
        ) { bridge.screenInfo() }

        register(
            "list_ui_nodes",
            "列出当前界面的可交互控件（文字、类型、坐标、是否可点击）。" +
                "用于决定下一步点哪里，而不是凭猜测评坐标。",
            Risk.SAFE,
            T.objectSchema(
                mapOf(
                    "limit" to T.prop(
                        "integer", "最多返回多少个控件，默认 40",
                        minimum = 1.0, maximum = 100.0
                    )
                )
            )
        ) { args -> bridge.listUiNodes(args.intOrNull("limit") ?: 40) }

        register(
            "get_current_app",
            "返回当前前台应用的包名。",
            Risk.SAFE,
            T.objectSchema(emptyMap())
        ) { bridge.currentApp() }

        // ---- interaction (asks once per session) ----

        register(
            "tap",
            "在指定屏幕坐标点击一次。坐标必须落在 get_screen_info 报告的屏幕范围内。",
            Risk.NORMAL,
            T.objectSchema(
                mapOf(
                    "x" to T.prop("integer", "屏幕横坐标（像素）", minimum = 0.0),
                    "y" to T.prop("integer", "屏幕纵坐标（像素）", minimum = 0.0)
                ),
                required = listOf("x", "y")
            )
        ) { args -> bridge.tap(args.intOrNull("x") ?: 0, args.intOrNull("y") ?: 0) }

        register(
            "long_press",
            "在指定屏幕坐标长按。",
            Risk.NORMAL,
            T.objectSchema(
                mapOf(
                    "x" to T.prop("integer", "屏幕横坐标（像素）", minimum = 0.0),
                    "y" to T.prop("integer", "屏幕纵坐标（像素）", minimum = 0.0),
                    "duration_ms" to T.prop(
                        "integer", "长按时长，默认 600ms",
                        minimum = 300.0, maximum = 5000.0
                    )
                ),
                required = listOf("x", "y")
            )
        ) { args ->
            bridge.longPress(
                args.intOrNull("x") ?: 0,
                args.intOrNull("y") ?: 0,
                args.intOrNull("duration_ms") ?: 600
            )
        }

        register(
            "swipe",
            "从一个点滑动到另一个点（滚动、翻页）。",
            Risk.NORMAL,
            T.objectSchema(
                mapOf(
                    "x1" to T.prop("integer", "起点横坐标", minimum = 0.0),
                    "y1" to T.prop("integer", "起点纵坐标", minimum = 0.0),
                    "x2" to T.prop("integer", "终点横坐标", minimum = 0.0),
                    "y2" to T.prop("integer", "终点纵坐标", minimum = 0.0),
                    "duration_ms" to T.prop(
                        "integer", "滑动时长，默认 300ms",
                        minimum = 100.0, maximum = 3000.0
                    )
                ),
                required = listOf("x1", "y1", "x2", "y2")
            )
        ) { args ->
            bridge.swipe(
                args.intOrNull("x1") ?: 0, args.intOrNull("y1") ?: 0,
                args.intOrNull("x2") ?: 0, args.intOrNull("y2") ?: 0,
                args.intOrNull("duration_ms") ?: 300
            )
        }

        register(
            "input_text",
            "向当前聚焦的输入框输入文字。",
            Risk.NORMAL,
            T.objectSchema(
                mapOf("text" to T.prop("string", "要输入的文本")),
                required = listOf("text")
            )
        ) { args -> bridge.inputText(args.stringOrNull("text").orEmpty()) }

        register(
            "press_global_action",
            "触发系统级动作：返回、主页、最近任务、通知栏。",
            Risk.NORMAL,
            T.objectSchema(
                mapOf(
                    "action" to T.prop(
                        "string", "要触发的动作",
                        enumValues = listOf("back", "home", "recents", "notifications")
                    )
                ),
                required = listOf("action")
            )
        ) { args -> bridge.globalAction(args.stringOrNull("action").orEmpty()) }

        register(
            "launch_app",
            "按包名启动一个应用。",
            Risk.NORMAL,
            T.objectSchema(
                mapOf("package" to T.prop("string", "应用包名，如 com.tencent.mm")),
                required = listOf("package")
            ),
            summarize = { args -> args.stringOrNull("package")?.let { "启动应用 $it" } }
        ) { args -> bridge.launchApp(args.stringOrNull("package").orEmpty()) }

        // ---- sensitive / privileged (re-confirmed every time) ----

        register(
            "force_stop_app",
            "强制停止一个应用（含其后台进程）。破坏性：会让该应用未保存的进度丢失。",
            Risk.DANGEROUS,
            T.objectSchema(
                mapOf("package" to T.prop("string", "应用包名")),
                required = listOf("package")
            ),
            summarize = { args -> args.stringOrNull("package")?.let { "停止应用 $it" } }
        ) { args -> bridge.forceStopApp(args.stringOrNull("package").orEmpty()) }

        register(
            "kill_background_apps",
            "清理第三方后台应用（保留应用自身与白名单）。破坏性操作。",
            Risk.DANGEROUS,
            T.objectSchema(
                mapOf("whitelist" to T.prop("string", "可选：不想被清理的包名，逗号分隔"))
            ),
            summarize = { args ->
                val w = args.stringOrNull("whitelist")
                if (w.isNullOrBlank()) "清理全部第三方后台应用（无白名单）" else "清理后台，保留 $w"
            }
        ) { args -> bridge.killBackgroundApps(args.stringOrNull("whitelist").orEmpty()) }

        register(
            "run_shell",
            "以无障碍权限执行一条 shell 命令并返回输出。高危：可修改系统状态。",
            Risk.DANGEROUS,
            T.objectSchema(
                mapOf("command" to T.prop("string", "shell 命令，例如 dumpsys window | head -5")),
                required = listOf("command")
            ),
            summarize = { args -> args.stringOrNull("command")?.let { "`$it`" } }
        ) { args -> bridge.runShell(args.stringOrNull("command").orEmpty()) }
    }
}
