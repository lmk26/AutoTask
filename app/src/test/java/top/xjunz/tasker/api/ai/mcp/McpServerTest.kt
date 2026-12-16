/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the protocol and guard rails without a device: a fake bridge
 * records what would have run, so we can assert that validation really stops
 * bad parameters before they reach automation.
 *
 * @author chenyubo10665 2026/11/03
 */
class McpServerTest {

    /** Records every call instead of touching the device. */
    private class FakeBridge : McpAutomationBridge {
        val calls = mutableListOf<String>()
        val screens = mutableListOf<Pair<Int, Int>>()

        override suspend fun screenInfo(): String { calls += "screenInfo"; return "720x1280" }
        override suspend fun listUiNodes(limit: Int): String { calls += "listUiNodes($limit)"; return "nodes" }
        override suspend fun currentApp(): String { calls += "currentApp"; return "pkg" }
        override suspend fun tap(x: Int, y: Int): String { calls += "tap($x,$y)"; return "ok" }
        override suspend fun longPress(x: Int, y: Int, durationMs: Int): String {
            calls += "longPress($x,$y,$durationMs)"; return "ok"
        }
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
            calls += "swipe($x1,$y1,$x2,$y2,$durationMs)"; return "ok"
        }
        override suspend fun inputText(text: String): String { calls += "inputText($text)"; return "ok" }
        override suspend fun globalAction(action: String): String { calls += "globalAction($action)"; return "ok" }
        override suspend fun launchApp(pkg: String): String { calls += "launchApp($pkg)"; return "ok" }
        override suspend fun forceStopApp(pkg: String): String { calls += "forceStopApp($pkg)"; return "ok" }
        override suspend fun killBackgroundApps(whitelist: String): String {
            calls += "killBackground($whitelist)"; return "ok"
        }
        override suspend fun runShell(command: String): String { calls += "runShell($command)"; return "ok" }
        override fun close() { calls += "close" }
    }

    private class FakeDevice(
        private val size: Pair<Int, Int>? = 720 to 1280,
        private val installed: Set<String> = setOf("com.tencent.mm")
    ) : McpDeviceQueries {
        override suspend fun screenSize(): ScreenSize? =
            size?.let { ScreenSize(it.first, it.second) }

        override suspend fun isPackageInstalled(pkg: String): Boolean? = pkg in installed
    }

    private fun buildServer(bridge: McpAutomationBridge = FakeBridge(),
                            device: McpDeviceQueries = FakeDevice()): McpServer =
        McpServer(McpToolRegistry(bridge), McpInputValidator(device))

    private fun callTool(name: String, args: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", JsonPrimitive(1))
        put("method", "tools/call")
        put("params", buildJsonObject {
            put("name", name)
            put("arguments", args)
        })
    }.toString()

    // ---- protocol ----

    @Test
    fun `initialize then tools_list advertises every tool`() {
        runBlockingTest {
            val server = buildServer()
            val init = server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            assertNotNull(init)
            assertTrue(init!!.contains("protocolVersion"))

            val list = server.handle("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
            assertNotNull(list)
            val text = list!!
            assertTrue(text.contains("tap"))
            assertTrue(text.contains("force_stop_app"))
            assertTrue(text.contains("run_shell"))
            // Observation tools must be present too.
            assertTrue(text.contains("get_screen_info"))
        }
    }

    @Test
    fun `unknown method returns an error, not a crash`() {
        runBlockingTest {
            val server = buildServer()
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle("""{"jsonrpc":"2.0","id":9,"method":"bogus","params":{}}""")
            assertNotNull(resp)
            assertTrue(resp!!.contains("-32601"))
        }
    }

    @Test
    fun `malformed json produces a parse error`() {
        runBlockingTest {
            val server = buildServer()
            val resp = server.handle("not json at all")
            assertNotNull(resp)
            assertTrue(resp!!.contains("-32700"))
        }
    }

    @Test
    fun `notification gets no response`() {
        runBlockingTest {
            val server = buildServer()
            assertNull(server.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        }
    }

    // ---- validation: the whole point of the guard rail ----

    @Test
    fun `tap outside the screen is rejected and never reaches the bridge`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("tap", buildJsonObject {
                put("x", JsonPrimitive(9999))
                put("y", JsonPrimitive(10))
            }))
            assertNotNull(resp)
            assertTrue("应当拒绝越界坐标", resp!!.contains("超出屏幕范围"))
            assertFalse("越界坐标不能真的点到设备上", bridge.calls.any { it.startsWith("tap(") })
        }
    }

    @Test
    fun `tap inside the screen executes`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            server.handle(callTool("tap", buildJsonObject {
                put("x", JsonPrimitive(360))
                put("y", JsonPrimitive(640))
            }))
            assertTrue(bridge.calls.contains("tap(360,640)"))
        }
    }

    @Test
    fun `missing required argument is rejected`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("tap", buildJsonObject {
                put("x", JsonPrimitive(100))
            }))
            assertTrue(resp!!.contains("缺少必填参数"))
            assertFalse(bridge.calls.any { it.startsWith("tap(") })
        }
    }

    @Test
    fun `unknown argument is rejected`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("tap", buildJsonObject {
                put("x", JsonPrimitive(10))
                put("y", JsonPrimitive(10))
                put("z", JsonPrimitive(10))
            }))
            assertTrue(resp!!.contains("不允许的参数"))
        }
    }

    @Test
    fun `value outside the declared range is rejected`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("list_ui_nodes", buildJsonObject {
                put("limit", JsonPrimitive(500))
            }))
            assertTrue(resp!!.contains("不能大于"))
            assertFalse(bridge.calls.any { it.startsWith("listUiNodes(") })
        }
    }

    @Test
    fun `enum violation is rejected`() {
        runBlockingTest {
            val server = buildServer()
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("press_global_action", buildJsonObject {
                put("action", JsonPrimitive("reboot"))
            }))
            assertTrue(resp!!.contains("只能是"))
        }
    }

    @Test
    fun `uninstalled package is rejected`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("launch_app", buildJsonObject {
                put("package", JsonPrimitive("com.nonexistent.app"))
            }))
            assertTrue(resp!!.contains("未安装"))
            assertFalse(bridge.calls.any { it.startsWith("launchApp(") })
        }
    }

    @Test
    fun `malformed package name is rejected before the installed check`() {
        runBlockingTest {
            val server = buildServer()
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("force_stop_app", buildJsonObject {
                put("package", JsonPrimitive("'; rm -rf / #"))
            }))
            assertTrue(resp!!.contains("包名格式非法"))
        }
    }

    @Test
    fun `destructive shell command is refused`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("run_shell", buildJsonObject {
                put("command", JsonPrimitive("rm -rf /"))
            }))
            assertTrue("破坏性命令必须被拦下", resp!!.contains("已拒绝执行"))
            assertFalse(bridge.calls.any { it.startsWith("runShell(") })
        }
    }

    @Test
    fun `harmless shell command runs`() {
        runBlockingTest {
            val bridge = FakeBridge()
            val server = buildServer(bridge)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            server.handle(callTool("run_shell", buildJsonObject {
                put("command", JsonPrimitive("dumpsys window | head -5"))
            }))
            assertTrue(bridge.calls.any { it.startsWith("runShell(") })
        }
    }

    @Test
    fun `swipe with identical endpoints is rejected`() {
        runBlockingTest {
            val server = buildServer()
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("swipe", buildJsonObject {
                put("x1", JsonPrimitive(100)); put("y1", JsonPrimitive(100))
                put("x2", JsonPrimitive(100)); put("y2", JsonPrimitive(100))
            }))
            assertTrue(resp!!.contains("起止点相同"))
        }
    }

    @Test
    fun `tool execution failure becomes an error result not a protocol error`() {
        runBlockingTest {
            val failing = object : McpAutomationBridge by FakeBridge() {
                override suspend fun tap(x: Int, y: Int): String = throw IllegalStateException("boom")
            }
            val server = buildServer(failing)
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            val resp = server.handle(callTool("tap", buildJsonObject {
                put("x", JsonPrimitive(10)); put("y", JsonPrimitive(10))
            }))
            assertNotNull(resp)
            assertTrue(resp!!.contains("\"isError\":true"))
            assertFalse("工具异常不应变成 JSON-RPC 错误", resp.contains("\"error\""))
        }
    }

    @Test
    fun `close stops serving`() {
        runBlockingTest {
            val server = buildServer()
            server.handle("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
            server.close()
            assertNull(server.handle("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""))
        }
    }

    private fun runBlockingTest(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }
}
