/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.storage

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.task.applet.criterion.TopActMatchesCriterion
import top.xjunz.tasker.task.applet.flow.FindUiObjectInCurrentWindow

class LegacyTaskImporterTest {

    private fun linkTree(flow: Flow) {
        flow.forEachIndexed { idx, child ->
            child.parent = flow
            child.index = idx
            if (child is Flow) linkTree(child)
        }
    }

    private fun collectAll(applet: Applet, out: MutableList<Applet> = mutableListOf()): List<Applet> {
        out.add(applet)
        if (applet is Flow) {
            for (child in applet) {
                collectAll(child, out)
            }
        }
        return out
    }

    @Test
    fun convertQidianLegacyTaskSucceedsWithoutDroppingSteps() {
        val raw = """
            {
              "f": {
                "id": 46384,
                "e": [
                  {
                    "id": 46807,
                    "rft": { "5": "当前时间" }
                  },
                  {
                    "id": 62344,
                    "e": [
                      {
                        "id": 1014779,
                        "r": 1,
                        "vs": { "0": "[\"com.qidian.QDReader\"]" }
                      }
                    ]
                  },
                  {
                    "id": 5402035,
                    "e": [
                      {
                        "id": 1110287,
                        "i": true,
                        "vs": { "0": "[\"com.qidian.QDReader/.ui.activity.QDBrowserActivity\"]" }
                      }
                    ]
                  },
                  {
                    "id": 17497,
                    "e": [
                      { "id": 5434339 }
                    ]
                  },
                  {
                    "id": 44011,
                    "r": 2,
                    "e": [
                      {
                        "id": 6322584,
                        "rft": { "0": "去完成" },
                        "e": [
                          { "id": 1469316, "vs": { "0": "android.widget.TextView" } },
                          { "id": 1465164, "vs": { "0": "去完成" } },
                          { "id": 1480920 }
                        ]
                      }
                    ]
                  },
                  {
                    "id": 17497,
                    "e": [
                      { "id": 5358984, "rfc": { "0": "去完成" } }
                    ]
                  },
                  {
                    "id": 44011,
                    "r": 2,
                    "e": [
                      {
                        "id": 6322584,
                        "rft": { "0": "我知道了" },
                        "e": [
                          { "id": 1469316, "en": false, "vs": { "0": "android.view.View" } },
                          { "id": 1491626, "en": false, "vs": { "0": "知道了" } },
                          { "id": 1480920, "en": false },
                          { "id": 1465543, "vs": { "0": "1-1-1-1-1-1-1-1-1-1-1-1-1-2-1-4-1" } },
                          { "id": 1469316, "vs": { "0": "android.widget.TextView" } },
                          { "id": 1465164, "vs": { "0": "知道了" } },
                          { "id": 1480920 }
                        ]
                      }
                    ]
                  },
                  {
                    "id": 17497,
                    "e": [
                      { "id": 5358984, "rfc": { "0": "我知道了" } }
                    ]
                  }
                ]
              },
              "m": {
                "ti": "起点自动看广告",
                "c": 1713197914407,
                "m": 1758507113204,
                "s": 1228696857,
                "v": 56,
                "tid": "5632c24c-8502-4bb2-853f-1b227ead6297",
                "li": { "o": 0, "it": 1758506499194 }
              }
            }
        """.trimIndent()

        val result = LegacyTaskImporter.convert(Json.parseToJsonElement(raw))

        assertNull("Conversion should succeed", result.failure)
        assertTrue("No steps should be dropped: ${result.dropped}", result.dropped.isEmpty())
        val task = result.task
        assertNotNull(task)

        val root = task!!.requireFlow()
        linkTree(root)
        assertNull("Static check should pass", root.performStaticCheck())

        val all = collectAll(root)
        val topAct = all.filterIsInstance<TopActMatchesCriterion>().single()
        assertTrue("topActMatches should preserve inversion", topAct.isInverted)
        assertEquals(
            "com.qidian.QDReader/.ui.activity.QDBrowserActivity",
            topAct.values[0]
        )

        val uiSearches = all.filterIsInstance<FindUiObjectInCurrentWindow>()
        assertEquals(2, uiSearches.size)
        assertEquals(listOf("去完成", "我知道了"), uiSearches.map { it.referents[0] })

        val indexesNode = all.singleOrNull { it.id == 1465543 }
        assertNotNull("indexesInRoot (0x16/23751) should be preserved", indexesNode)
        assertEquals("1-1-1-1-1-1-1-1-1-1-1-1-1-2-1-4-1", indexesNode!!.values[0])
    }

    @Test
    fun invertedFlagOnNonInvertibleOptionIsDroppedGracefully() {
        // 5434339 = ControlActionRegistry.stopshipTask (not invertible)
        val raw = """
            {
              "f": {
                "id": 46384,
                "e": [
                  {
                    "id": 17497,
                    "e": [
                      { "id": 5434339, "i": true }
                    ]
                  }
                ]
              },
              "m": { "ti": "test-non-invertible" }
            }
        """.trimIndent()

        val result = LegacyTaskImporter.convert(Json.parseToJsonElement(raw))
        assertNull(result.failure)
        assertNotNull(result.task)
        assertTrue(result.needsAttention.any { it.contains("不支持取反") })
    }
}
