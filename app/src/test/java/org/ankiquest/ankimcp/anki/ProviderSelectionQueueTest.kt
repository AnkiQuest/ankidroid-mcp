// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest.ankimcp.anki

import org.ankiquest.ankimcp.log.TunnelLog
import org.ankiquest.ankimcp.tunnel.ElapsedClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderSelectionQueueTest {
    private class Selection(var app: FlashcardApp?) : AnkiDroidAvailability {
        override fun selection() = app?.let { FlashcardSelection(it, 0) }
        override fun trust() = if (app == null) ProviderTrust.NotInstalled else ProviderTrust.Trusted
        override fun hasPermission() = app != null
        override fun version() = app?.let { AnkiDroidVersion(22503300, "2.25.3") }
    }

    private class RecordingProvider(private val selection: Selection) : AnkiProvider {
        val writes = mutableListOf<FlashcardApp>()
        val reads = mutableListOf<FlashcardApp>()
        var produceRows: (() -> List<ProviderRow>?) = { emptyList() }
        override fun query(path: String, projection: List<String>?, selection: String?, selectionArgs: List<String>?, sortOrder: String?): ProviderCall<List<ProviderRow>> {
            reads += checkNotNull(this.selection.app)
            return ProviderCall(produceRows(), 0, viaClient = true, clientDied = false)
        }
        override fun delete(path: String, selection: String?, selectionArgs: List<String>?): ProviderCall<Int> {
            writes += checkNotNull(this.selection.app)
            return ProviderCall(1, 0, viaClient = true, clientDied = false)
        }
    }

    private fun queuedWrite(start: FlashcardApp, next: FlashcardApp): Pair<AnkiResult<Int>, List<FlashcardApp>> =
        runBlocking {
            val selection = Selection(start)
            val provider = RecordingProvider(selection)
            val queued = CompletableDeferred<Runnable>()
            val repository = AnkiDroidRepository(provider, selection, { queued.complete(it) }, TunnelLog(mirrorToLogcat = false), ElapsedClock.Monotonic)
            val result = async { repository.deleteNote(123) }

            val work = withTimeout(5_000) { queued.await() }
            selection.app = next
            repository.releaseProviderClient("test selection changed")
            work.run()

            withTimeout(5_000) { result.await() } to provider.writes
        }

    @Test
    fun queuedWriteCannotFollowNewSelection() {
        val (result, writes) = queuedWrite(FlashcardApp.ANKIDROID, FlashcardApp.ANKIQUEST)
        assertTrue("expected NotSent, got $result; writes=$writes", result is AnkiResult.NotSent)
        assertEquals(emptyList<FlashcardApp>(), writes)
    }

    @Test
    fun afterPreflightReadWriteCannotFollowSelection() = runBlocking {
        val selection = Selection(FlashcardApp.ANKIDROID)
        val provider = RecordingProvider(selection)
        val repository = AnkiDroidRepository(provider, selection, { it.run() }, TunnelLog(mirrorToLogcat = false), ElapsedClock.Monotonic)
        val result = withContext(CallBudget(20_000)) {
            assertTrue("initial read", repository.listDecks() is AnkiResult.Success)
            selection.app = FlashcardApp.ANKIQUEST
            repository.releaseProviderClient("test selection changed")
            repository.deleteNote(123)
        }
        assertTrue("expected NotSent, got $result; writes=${provider.writes}", result is AnkiResult.NotSent)
        assertEquals(emptyList<FlashcardApp>(), provider.writes)
        assertEquals(AnkiResult.Success(1), repository.deleteNote(123))
        assertEquals(listOf(FlashcardApp.ANKIQUEST), provider.writes)
    }

    @Test
    fun confirmationReadCannotFollowSelection() = runBlocking {
        val selection = Selection(FlashcardApp.ANKIDROID)
        val provider = RecordingProvider(selection)
        val repository = AnkiDroidRepository(provider, selection, { it.run() }, TunnelLog(mirrorToLogcat = false), ElapsedClock.Monotonic)
        val result = withContext(CallBudget(20_000)) {
            assertEquals(AnkiResult.Success(1), repository.deleteNote(123))
            selection.app = FlashcardApp.ANKIQUEST
            repository.releaseProviderClient("test selection changed")
            repository.listDecks()
        }
        assertTrue("expected failed confirmation, got $result; reads=${provider.reads}", result is AnkiResult.Failure)
        assertEquals(listOf(FlashcardApp.ANKIDROID), provider.writes)
        assertEquals(emptyList<FlashcardApp>(), provider.reads)
    }

    @Test
    fun readRetryCannotFollowSelection() = runBlocking {
        val selection = Selection(FlashcardApp.ANKIDROID)
        val provider = RecordingProvider(selection).apply {
            produceRows = {
                if (selection.app == FlashcardApp.ANKIDROID) {
                    selection.app = FlashcardApp.ANKIQUEST
                    null
                } else {
                    emptyList()
                }
            }
        }
        val repository = AnkiDroidRepository(
            provider, selection, { it.run() }, TunnelLog(mirrorToLogcat = false), ElapsedClock.Monotonic,
            nullRetryDelaysMs = listOf(1L),
        )
        val result = repository.listDecks()
        assertTrue("expected failure, got $result; reads=${provider.reads}", result is AnkiResult.Failure)
        assertEquals(listOf(FlashcardApp.ANKIDROID), provider.reads)
    }

    private fun acquisitionChange(clientAvailable: Boolean): Pair<AnkiResult<Int>, List<FlashcardApp>> = runBlocking {
        val selection = Selection(FlashcardApp.ANKIDROID)
        val writes = mutableListOf<FlashcardApp>()
        val endpoint = object : ProviderEndpoint {
            override fun query(path: String, projection: Array<String>?, selection: String?, args: Array<String>?, sortOrder: String?) =
                error("unexpected query")
            override fun insert(path: String, values: Map<String, Any?>) = error("unexpected insert")
            override fun update(path: String, values: Map<String, Any?>, selection: String?, args: Array<String>?) =
                error("unexpected update")
            override fun delete(path: String, querySelection: String?, args: Array<String>?): Int {
                writes += checkNotNull(selection.app)
                return 1
            }
            override fun bulkInsert(path: String, rows: List<Map<String, Any?>>) = error("unexpected bulk insert")
        }
        val log = TunnelLog(mirrorToLogcat = false)
        val provider = EndpointAnkiProvider(
            acquire = {
                selection.app = FlashcardApp.ANKIQUEST
                if (clientAvailable) AutoCloseable {} else null
            },
            endpointOf = { endpoint },
            resolver = endpoint,
            log = log,
            clock = ElapsedClock.Monotonic,
        )
        val repository = AnkiDroidRepository(provider, selection, { it.run() }, log, ElapsedClock.Monotonic)
        repository.deleteNote(123) to writes
    }

    @Test
    fun acquisitionSwitchRejectsNewClient() {
        val (result, writes) = acquisitionChange(clientAvailable = true)
        assertTrue("expected NotSent, got $result; writes=$writes", result is AnkiResult.NotSent)
        assertEquals(emptyList<FlashcardApp>(), writes)
    }

    @Test
    fun acquisitionSwitchRejectsResolverFallback() {
        val (result, writes) = acquisitionChange(clientAvailable = false)
        assertTrue("expected NotSent, got $result; writes=$writes", result is AnkiResult.NotSent)
        assertEquals(emptyList<FlashcardApp>(), writes)
    }

    @Test
    fun queuedWriteCanUseSameSelection() {
        val (result, writes) = queuedWrite(FlashcardApp.ANKIDROID, FlashcardApp.ANKIDROID)
        assertEquals(AnkiResult.Success(1), result)
        assertEquals(listOf(FlashcardApp.ANKIDROID), writes)
    }
}
