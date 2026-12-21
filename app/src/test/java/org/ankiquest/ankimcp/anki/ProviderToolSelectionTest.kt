// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest.ankimcp.anki

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.ankiquest.ankimcp.ankiTools
import org.ankiquest.ankimcp.log.TunnelLog
import org.ankiquest.ankimcp.mcp.McpServer
import org.ankiquest.ankimcp.mcp.ToolRegistry
import org.ankiquest.ankimcp.tunnel.ElapsedClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drive the real registered create_deck tool through the real MCP server. */
class ProviderToolSelectionTest {
    private class Selection : AnkiDroidAvailability {
        var app = FlashcardApp.ANKIDROID
        override fun selection() = FlashcardSelection(app, 0)
        override fun trust() = ProviderTrust.Trusted
        override fun hasPermission() = true
        override fun version() = AnkiDroidVersion(22503300, "2.25.3")
    }

    private fun createDeck(switch: Boolean) = runBlocking {
        val selected = Selection()
        val writes = mutableListOf<FlashcardApp>()
        val reads = mutableListOf<FlashcardApp>()
        val provider = object : AnkiProvider {
            override fun query(path: String, projection: List<String>?, selection: String?, selectionArgs: List<String>?, sortOrder: String?): ProviderCall<List<ProviderRow>> {
                reads += selected.app
                val decks = buildList {
                    add(DeckRow(1, "Default", "[0,0,0]", "false"))
                    if (writes.isNotEmpty()) add(DeckRow(7, "Target", "[0,0,0]", "false"))
                }
                if (switch) selected.app = FlashcardApp.ANKIQUEST
                return ProviderCall(decks.toRows(), 0, true, false)
            }
            override fun insert(path: String, values: Map<String, Any?>): ProviderCall<String> {
                writes += selected.app
                return ProviderCall("content://fake/decks/7", 0, true, false)
            }
        }
        val repo = AnkiDroidRepository(provider, selected, { it.run() }, TunnelLog(mirrorToLogcat = false), ElapsedClock.Monotonic)
        val server = McpServer(ToolRegistry(ankiTools(repo, sync = { SyncRequest.NotificationPosted })), "test")
        val response = server.handleMessage("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_deck","arguments":{"deck_name":"Target"}}}""")
        Triple(response, writes, reads)
    }

    @Test
    fun createDeckStopsAfterPreflightSwitch() {
        val (response, writes, reads) = createDeck(switch = true)
        assertEquals(emptyList<FlashcardApp>(), writes)
        assertEquals(listOf(FlashcardApp.ANKIDROID), reads)
        assertTrue(response.toString(), response!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content == "true")
    }

    @Test
    fun createDeckCompletesOnSameProvider() {
        val (response, writes, reads) = createDeck(switch = false)
        assertEquals(listOf(FlashcardApp.ANKIDROID), writes)
        assertEquals(listOf(FlashcardApp.ANKIDROID, FlashcardApp.ANKIDROID), reads)
        assertTrue(response.toString(), response!!["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content == "false")
    }
}
