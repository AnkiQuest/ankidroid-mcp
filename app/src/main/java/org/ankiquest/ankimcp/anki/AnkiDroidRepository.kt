package org.ankiquest.ankimcp.anki

import org.ankiquest.ankimcp.log.TunnelLog
import org.ankiquest.ankimcp.tunnel.ElapsedClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

data class DeckCounts(val new: Long, val learn: Long, val review: Long)

data class Deck(
    val id: Long,
    val name: String,
    val isFiltered: Boolean,
    /** Null if AnkiDroid did not return DECK_COUNTS for this deck. */
    val counts: DeckCounts?,
)

/** A deck with its options group (preset) as AnkiDroid's legacy deck config JSON. */
data class DeckOptions(val id: Long, val name: String, val isFiltered: Boolean, val optionsJson: String?)

/** A note type as the `models` URI returns it. */
data class NoteType(
    val id: Long,
    val name: String,
    val fieldNames: List<String>,
    val css: String,
    val latexPre: String,
    val latexPost: String,
    /** The provider's `type` column: 1 for a cloze note type. */
    val isCloze: Boolean = false,
)

data class CardTemplate(val ord: Int, val name: String, val front: String, val back: String)

enum class NoteField(internal val column: String) {
    MODEL_ID(FlashCardsContract.Note.MID),
    FIELDS(FlashCardsContract.Note.FLDS),
    TAGS(FlashCardsContract.Note.TAGS),
    MOD(FlashCardsContract.Note.MOD),
}

/** A note; properties not requested with [NoteField] are null. */
data class NoteData(
    val id: Long,
    val modelId: Long? = null,
    /** Field values in note type order. */
    val fields: List<String>? = null,
    val tags: List<String>? = null,
    /** Last modification, epoch seconds. */
    val mod: Long? = null,
)

enum class CardField(internal val column: String) {
    NOTE_ID(FlashCardsContract.Card.NOTE_ID),
    ORD(FlashCardsContract.Card.CARD_ORD),
    DECK_ID(FlashCardsContract.Card.DECK_ID),
    ORIGINAL_DECK_ID(FlashCardsContract.Card.ORIGINAL_DECK_ID),

    /** Rendered question without the note type CSS (`question_simple`, same text as desktop's `question_text`). */
    QUESTION(FlashCardsContract.Card.QUESTION_SIMPLE),

    /** Rendered answer without the note type CSS (`answer_simple`). */
    ANSWER(FlashCardsContract.Card.ANSWER_SIMPLE),
    TYPE(FlashCardsContract.Card.TYPE),
    QUEUE(FlashCardsContract.Card.RAW_QUEUE),
    DUE(FlashCardsContract.Card.RAW_DUE),
    INTERVAL(FlashCardsContract.Card.INTERVAL),
    FACTOR(FlashCardsContract.Card.RAW_SM2_FACTOR),
    REPS(FlashCardsContract.Card.REPS),
    LAPSES(FlashCardsContract.Card.LAPSES),
    STABILITY(FlashCardsContract.Card.FSRS_STABILITY),
    DIFFICULTY(FlashCardsContract.Card.FSRS_DIFFICULTY),
    DECAY(FlashCardsContract.Card.FSRS_DECAY),
    LAST_REVIEW_SECS(FlashCardsContract.Card.LAST_REVIEW_TIME_SECONDS),

    /** AnkiDroid 2.25 or newer only. */
    FLAGS(FlashCardsContract.Card.FLAGS),
}

/** A note for [AnkiDroidRepository.addNotesToDeck]: [fields] in note type order. */
data class NewNote(val modelId: Long, val fields: List<String>, val tags: List<String>)

/** A card; properties not requested with [CardField] are null, and so are FSRS values AnkiDroid has none for. */
data class CardData(
    val id: Long,
    val noteId: Long? = null,
    val ord: Int? = null,
    val deckId: Long? = null,
    val originalDeckId: Long? = null,
    val question: String? = null,
    val answer: String? = null,
    val type: Int? = null,
    val queue: Int? = null,
    val due: Long? = null,
    val interval: Long? = null,
    val factor: Long? = null,
    val reps: Long? = null,
    val lapses: Long? = null,
    val stability: Double? = null,
    val difficulty: Double? = null,
    val decay: Double? = null,
    val lastReviewSecs: Long? = null,
    val flags: Int? = null,
)

/** The scheduler's next card: AnkiDroid's `schedule` URI identifies it by note and template ordinal. */
data class ScheduledCard(val noteId: Long, val ord: Int)

/**
 * One time budget shared by every repository call made in its coroutine context (D57): a tool
 * runs under one, so a chain of calls ends with [AnkiResult.TooSlow] before the tunnel's and
 * relay's own timeouts instead of each call getting the full [AnkiDroidRepository] timeout. The
 * clock starts at the first call that reads it, on the repository's clock.
 */
class CallBudget(val totalMs: Long) : AbstractCoroutineContextElement(CallBudget) {
    companion object Key : CoroutineContext.Key<CallBudget>

    private val startMs = AtomicLong(Long.MIN_VALUE)
    private val selection = AtomicReference<FlashcardSelection?>()

    /** The first provider-dependent operation binds the whole tool to this identity. */
    fun bindSelection(current: FlashcardSelection): Boolean {
        selection.compareAndSet(null, current)
        return selection.get() == current
    }

    /** Milliseconds left at [nowMs]; the first call starts the budget. */
    fun remainingMs(nowMs: Long): Long {
        startMs.compareAndSet(Long.MIN_VALUE, nowMs)
        return totalMs - (nowMs - startMs.get())
    }
}

/** Outcome of a provider call; every failure carries a user-readable message. */
sealed interface AnkiResult<out T> {
    data class Success<T>(val value: T) : AnkiResult<T>

    sealed interface Failure : AnkiResult<Nothing> {
        val message: String
    }

    data object NotInstalled : Failure {
        override val message = "AnkiDroid is not installed on this phone. Install AnkiDroid from Google Play " +
            "and open it once, then try again."
    }

    /** A known flashcard app is installed, but the user has not picked it yet (D65). */
    data object NoAppChosen : Failure {
        override val message = "The AnkiMCP app on this phone has no flashcard app chosen. Open it and " +
            "choose the flashcard app to use, then try again."
    }

    /** `com.ichi2.anki` is installed, but its provider is not genuine AnkiDroid's (D66). */
    data object Untrusted : Failure {
        override val message = "The app installed as AnkiDroid on this phone is not an AnkiDroid release " +
            "(it is not signed with AnkiDroid's key, or another app holds AnkiDroid's data provider), so " +
            "AnkiMCP does not use it. Install AnkiDroid from Google Play, F-Droid or its GitHub releases, then try again."
    }

    data object PermissionDenied : Failure {
        override val message = "The AnkiMCP app on this phone does not have permission to access AnkiDroid. " +
            "Open it and grant the AnkiDroid database permission."
    }

    /** AnkiDroid is older than the tool set needs (D57). */
    data class Outdated(val installed: String, val required: String) : Failure {
        override val message = "This needs AnkiDroid $required or newer; the phone has AnkiDroid $installed. " +
            "Update AnkiDroid to $required or newer, then try again."
    }

    data class NotReady(val detail: String?) : Failure {
        override val message = "AnkiDroid is not ready: its collection storage is not configured. Open " +
            "AnkiDroid on the phone and finish its first-run setup, then try again." +
            (detail?.let { " ($it)" } ?: "")
    }

    /** AnkiDroid refused the request (an `IllegalArgumentException` from the provider). */
    data class Rejected(val detail: String) : Failure {
        override val message = "AnkiDroid rejected the request: $detail"
    }

    /** A call got no answer within the timeout. */
    data class NotResponding(val timeoutMs: Long) : Failure {
        override val message = "AnkiDroid is not responding (no answer within ${timeoutMs / 1000} seconds). " +
            "Restart AnkiDroid on the phone (close it from recent apps or force-stop it, then open it again) " +
            "and try again."
    }

    /**
     * A write reached AnkiDroid but did not come back with a result, so it may or may not have
     * been applied (D57). [operation] reads as the object of "whether ... happened".
     */
    data class OutcomeUnknown(val operation: String, val reason: String) : Failure {
        override val message = "$reason, so it is unknown whether $operation happened. Check AnkiDroid on the " +
            "phone before repeating it."
    }

    /** A write that was not sent because the tool's budget was nearly used up; nothing changed (D57). */
    enum class NotSentReason { Budget, SelectionChanged }

    data class NotSent(val operation: String, val reason: NotSentReason = NotSentReason.Budget) : Failure {
        override val message = when (reason) {
            NotSentReason.Budget -> "Did not send $operation to AnkiDroid: this request had less than " +
                "${AnkiDroidRepository.MIN_WRITE_BUDGET_MS / 1000} seconds left. Nothing was changed; ask again."
            NotSentReason.SelectionChanged -> "Did not send $operation: the chosen flashcard app changed or is no longer ready. " +
                "This operation changed nothing; check any earlier operations before asking again."
        }
    }

    /** The tool's selected app is no longer the checked app; do not read from a replacement. */
    data object SelectionChanged : Failure {
        override val message = "The chosen flashcard app changed or is no longer ready. Ask again for the current app."
    }

    /** The calls of one tool together ran past its [CallBudget] (D57). */
    data class TooSlow(val budgetMs: Long) : Failure {
        override val message = "AnkiDroid is taking too long: this request did not finish within ${budgetMs / 1000} " +
            "seconds. Try a smaller request (for example a lower limit), or open AnkiDroid on the phone and ask again."
    }

    /** Every provider thread is busy and the wait queue is full. */
    data object Busy : Failure {
        override val message = "AnkiDroid is busy with other requests from AnkiMCP. Try again in a moment."
    }

    /**
     * Every attempt came back as a null cursor within [AnkiDroidRepository.FAST_NULL_MS], or
     * the last one hung: the phone refused the provider lookup or is holding the binder call
     * because it froze AnkiDroid (D51). [makerNames] is the phone's `FreezingOem.displayName`.
     */
    data class Frozen(val makerNames: String) : Failure {
        override val message = "AnkiDroid is running, but the phone has paused it in the background ($makerNames " +
            "phones do this to apps you aren't using), so it can't answer right now. Open " +
            "AnkiDroid on the phone, then ask again. No setting reliably stops this on these phones."
    }

    data class Unavailable(override val message: String) : Failure
}

/**
 * Reads from and writes to AnkiDroid's ContentProvider. Each provider call runs on
 * [providerExecutor] (a small bounded pool with a short queue, see [newProviderExecutor]). A
 * full queue fails fast with [AnkiResult.Busy].
 *
 * Every method needs AnkiDroid [RequiredVersion.TOOL_SET] or newer and returns
 * [AnkiResult.Outdated] below it (D57), except [listDecks] when called without a version.
 *
 * Reads: a null cursor usually means the OS had frozen AnkiDroid's process, so the query is
 * retried after each of [nullRetryDelaysMs] while the next retry still starts within
 * [nullRetryBudgetMs] of the first attempt (D44, D51). The retry is short because the freezer
 * also freezes our own process a few seconds after a thaw. One summary line per call records
 * when each attempt started, how long its query took and by which path, and how the call
 * ended. On a freezing-OEM phone ([freezingOemName] set), nulls that all came back fast are the
 * freezer's refusal and end as [AnkiResult.Frozen]; elsewhere every null ends as
 * [AnkiResult.Unavailable]. A note search that matches nothing also returns a null cursor;
 * [searchNotes] tells the two apart (D57).
 *
 * On a freezing-OEM phone a read attempt through the held client that has not answered after
 * [attemptTimeoutMs] (a binder call into a frozen AnkiDroid can be held by the freezer) is
 * checked with a cheap probe ([awaitUnlessFrozen]): no answer to the probe within
 * [probeTimeoutMs] ends the call as a hang, otherwise the attempt keeps going (D57). An attempt through the plain
 * resolver has no such limit, since it may cold-start AnkiDroid with a big collection. The path
 * is checked right before each attempt is submitted, so a client acquired during an attempt
 * does not bound that attempt. All attempts share the overall [timeoutMs], counted from the
 * first submission, whose expiry reports [AnkiResult.NotResponding].
 *
 * Writes ([write]) run exactly once: no null retry, no per-attempt limit, no dead-client retry.
 * One that started and got no answer within [timeoutMs], or whose AnkiDroid died under it, is
 * [AnkiResult.OutcomeUnknown] (D57).
 *
 * The provider keeps one client of AnkiDroid's provider for the process lifetime (D51);
 * [releaseProviderClient] drops it.
 */
class AnkiDroidRepository(
    private val provider: AnkiProvider,
    private val availability: AnkiDroidAvailability,
    private val providerExecutor: Executor,
    private val log: TunnelLog,
    private val clock: ElapsedClock,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val nullRetryDelaysMs: List<Long> = NULL_RETRY_DELAYS_MS,
    private val nullRetryBudgetMs: Long = NULL_RETRY_BUDGET_MS,
    private val attemptTimeoutMs: Long = ATTEMPT_TIMEOUT_MS,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
    /** Threads in [providerExecutor]; when calls abandoned as frozen hold all of them, nothing else can start. */
    private val poolSize: Int = MAX_PROVIDER_THREADS,
    /**
     * The maker names (`FreezingOem.displayName`) when the phone's skin freezes background apps,
     * null otherwise. Only then is a held-client attempt capped at [attemptTimeoutMs] and a
     * failure diagnosed as [AnkiResult.Frozen] (D51).
     */
    private val freezingOemName: String? = null,
) {
    /** A null-cursor attempt, [startMs] counted from the first attempt's start. */
    private class NullAttempt(val startMs: Long, val call: ProviderCall<*>) {
        /** The frozen signature (D51); a dead client's fallback counts by its own call's time. */
        val fast get() = call.tookMs < FAST_NULL_MS
    }

    private val scheduleTurn = Mutex()
    private val scheduleLock = ReentrantLock()

    private class ScheduleBusyException : Exception()

    /**
     * The install, permission and 2.24 checks every tool but `list_decks` runs before anything
     * else, so even a call that would not reach AnkiDroid reports an outdated AnkiDroid (D57).
     */
    fun checkToolSet(): AnkiResult.Failure? = precheck(RequiredVersion.TOOL_SET)

    /** The same checks against [required], e.g. [RequiredVersion.CARD_FLAGS]. */
    fun checkVersion(required: RequiredVersion): AnkiResult.Failure? = precheck(required)

    /** Drops the held provider client, e.g. on sign-out. Never waits for AnkiDroid. */
    fun releaseProviderClient(reason: String) {
        provider.releaseClient(reason)
    }

    /**
     * All decks with today's due counts. The `decks` URI works on every AnkiDroid version the app
     * supports, so `list_decks` passes a null [minVersion]; tools that go on to need 2.24 keep
     * the gate, so they fail the same way whatever the deck lookup finds.
     */
    suspend fun listDecks(minVersion: RequiredVersion? = RequiredVersion.TOOL_SET): AnkiResult<List<Deck>> {
        val noAnswer = "AnkiDroid did not answer the deck query. Open AnkiDroid on the phone once, then ask again."
        return read(noAnswer, minVersion) {
            query("decks", DECK_PROJECTION).map { rows ->
                rows.mapNotNull { row ->
                    val id = row.long(FlashCardsContract.Deck.DECK_ID) ?: return@mapNotNull null
                    val name = row.string(FlashCardsContract.Deck.DECK_NAME) ?: ""
                    if (id == 0L || name.isEmpty()) return@mapNotNull null
                    Deck(
                        id = id,
                        name = name,
                        isFiltered = parseBoolean(row.string(FlashCardsContract.Deck.DECK_DYN)),
                        counts = row.string(FlashCardsContract.Deck.DECK_COUNTS)?.let(::parseCounts),
                    )
                }
            }
        }
    }

    /** All decks with their options group JSON (`configDictForDeckId`). */
    suspend fun listDeckOptions(): AnkiResult<List<DeckOptions>> =
        read("AnkiDroid did not answer the deck options query. Open AnkiDroid on the phone once, then ask again.") {
            query("decks", DECK_OPTIONS_PROJECTION).map { rows ->
                rows.mapNotNull { row ->
                    val id = row.long(FlashCardsContract.Deck.DECK_ID) ?: return@mapNotNull null
                    val name = row.string(FlashCardsContract.Deck.DECK_NAME) ?: ""
                    if (id == 0L || name.isEmpty()) return@mapNotNull null
                    DeckOptions(
                        id = id,
                        name = name,
                        isFiltered = parseBoolean(row.string(FlashCardsContract.Deck.DECK_DYN)),
                        optionsJson = row.string(FlashCardsContract.Deck.OPTIONS),
                    )
                }
            }
        }

    suspend fun listNoteTypes(): AnkiResult<List<NoteType>> =
        read("AnkiDroid did not answer the note type query. Open AnkiDroid on the phone once, then ask again.") {
            query("models", NOTE_TYPE_PROJECTION).map { rows ->
                rows.mapNotNull { row ->
                    NoteType(
                        id = row.long(FlashCardsContract.Model._ID) ?: return@mapNotNull null,
                        name = row.string(FlashCardsContract.Model.NAME) ?: "",
                        fieldNames = row.string(FlashCardsContract.Model.FIELD_NAMES)?.let(::splitFields) ?: emptyList(),
                        css = row.string(FlashCardsContract.Model.CSS) ?: "",
                        latexPre = row.string(FlashCardsContract.Model.LATEX_PRE) ?: "",
                        latexPost = row.string(FlashCardsContract.Model.LATEX_POST) ?: "",
                        isCloze = row.long(FlashCardsContract.Model.TYPE) == 1L,
                    )
                }
            }
        }

    /** Card templates of note type [noteTypeId], in template order. */
    suspend fun listTemplates(noteTypeId: Long): AnkiResult<List<CardTemplate>> =
        read("AnkiDroid did not answer the template query. Open AnkiDroid on the phone once, then ask again.") {
            query("models/$noteTypeId/templates", TEMPLATE_PROJECTION).map { rows ->
                rows.mapNotNull { row ->
                    CardTemplate(
                        ord = row.long(FlashCardsContract.CardTemplate.ORD)?.toInt() ?: return@mapNotNull null,
                        name = row.string(FlashCardsContract.CardTemplate.NAME) ?: "",
                        front = row.string(FlashCardsContract.CardTemplate.QUESTION_FORMAT) ?: "",
                        back = row.string(FlashCardsContract.CardTemplate.ANSWER_FORMAT) ?: "",
                    )
                }.sortedBy { it.ord }
            }
        }

    /**
     * Notes matching the Anki search [query], ordered by id. AnkiDroid's `notes` search returns a
     * null cursor both when nothing matches and when AnkiDroid is frozen, and an invalid search
     * there throws an exception that does not cross the binder cleanly. So the same search runs
     * on `cards` first, asking only for ids: that cursor is never null while AnkiDroid answers,
     * an invalid search comes back as [AnkiResult.Rejected], and no matching card means no
     * matching note. Only a non-empty card match goes on to the `notes` search, where a null
     * cursor is then retried as frozen (D57). The two are separate reads, so each provider call
     * is its own attempt under the per-attempt cap.
     */
    suspend fun searchNotes(query: String, fields: Set<NoteField> = emptySet()): AnkiResult<List<NoteData>> {
        val noAnswer = "AnkiDroid did not answer the note search. Open AnkiDroid on the phone once, then ask again."
        val cards = read(noAnswer) { query("cards", ID_ONLY, query) }
        when (cards) {
            is AnkiResult.Failure -> return cards
            is AnkiResult.Success -> if (cards.value.isEmpty()) return AnkiResult.Success(emptyList())
        }
        val projection = listOf(FlashCardsContract.Note._ID) + NoteField.entries.filter { it in fields }.map { it.column }
        return read(noAnswer) {
            query("notes", projection, query).map { rows -> rows.mapNotNull(::noteOf).sortedBy { it.id } }
        }
    }

    /** Ids of the cards matching [query], ascending. Only asks AnkiDroid for ids, which it answers without rendering cards. */
    suspend fun searchCardIds(query: String): AnkiResult<List<Long>> =
        read("AnkiDroid did not answer the card search. Open AnkiDroid on the phone once, then ask again.") {
            query("cards", ID_ONLY, query).map { rows ->
                rows.mapNotNull { it.long(FlashCardsContract.Card._ID) }.sorted()
            }
        }

    /**
     * Cards matching [query] with [fields], ascending by id. AnkiDroid 2.24 and 2.25 render every
     * card's question and answer for any projection beyond the id, so keep the match small.
     */
    suspend fun searchCards(query: String, fields: Set<CardField>): AnkiResult<List<CardData>> {
        val projection = listOf(FlashCardsContract.Card._ID) + CardField.entries.filter { it in fields }.map { it.column }
        return read("AnkiDroid did not answer the card search. Open AnkiDroid on the phone once, then ask again.") {
            query("cards", projection, query).map { rows -> rows.mapNotNull(::cardOf).sortedBy { it.id } }
        }
    }

    /**
     * Cards [ids] with [fields], ascending by id; ids that do not exist are left out. Read in
     * `cid:` searches of at most [MAX_CARDS_PER_CALL] cards each, so no single call renders more.
     */
    suspend fun cardsByIds(ids: Collection<Long>, fields: Set<CardField>): AnkiResult<List<CardData>> {
        val cards = mutableListOf<CardData>()
        ids.filter { it > 0 }.distinct().chunked(MAX_CARDS_PER_CALL).forEach { chunk ->
            when (val result = searchCards("cid:${chunk.joinToString(",")}", fields)) {
                is AnkiResult.Success -> cards += result.value
                is AnkiResult.Failure -> return result
            }
        }
        return AnkiResult.Success(cards.sortedBy { it.id })
    }

    /**
     * The scheduler's next card in deck [deckId] (subdecks included): one entry, or none if
     * nothing is due. AnkiDroid selects the deck for the query and restores the previous
     * selection afterwards, which is not atomic: two of our schedule queries at once could leave
     * the wrong deck selected or read the other's queue. So they are serialised in two layers
     * (D57). Callers queue for [scheduleTurn] for up to [SCHEDULE_LOCK_WAIT_MS], outside the
     * read and so outside its freeze watch: a caller that does not get its turn reports
     * [AnkiResult.Busy], never Frozen. The provider thread then holds [scheduleLock] for the
     * whole binder call, which also covers a call whose caller already gave up; if such a call
     * is still running, the next one's `tryLock` fails at once and also reports Busy.
     */
    suspend fun nextScheduledCard(deckId: Long): AnkiResult<List<ScheduledCard>> {
        precheck(RequiredVersion.TOOL_SET)?.let { return it }
        if (withTimeoutOrNull(SCHEDULE_LOCK_WAIT_MS) { scheduleTurn.lock() } == null) return AnkiResult.Busy
        try {
            return readSchedule(deckId)
        } finally {
            scheduleTurn.unlock()
        }
    }

    private suspend fun readSchedule(deckId: Long): AnkiResult<List<ScheduledCard>> =
        read("AnkiDroid did not answer the schedule query. Open AnkiDroid on the phone once, then ask again.") {
            if (!scheduleLock.tryLock()) throw ScheduleBusyException()
            try {
                query(
                    "schedule",
                    listOf(FlashCardsContract.ReviewInfo.NOTE_ID, FlashCardsContract.ReviewInfo.CARD_ORD),
                    "limit=?,deckID=?",
                    listOf("1", deckId.toString()),
                )
            } finally {
                scheduleLock.unlock()
            }.map { rows ->
                rows.mapNotNull { row ->
                    val noteId = row.long(FlashCardsContract.ReviewInfo.NOTE_ID) ?: return@mapNotNull null
                    val ord = row.long(FlashCardsContract.ReviewInfo.CARD_ORD) ?: return@mapNotNull null
                    ScheduledCard(noteId, ord.toInt())
                }.take(1)
            }
        }

    // --- Writes (D57). Each is one provider call through [write]; tools re-read to confirm. ---

    /** Creates deck [name] (AnkiDroid refuses an existing or invalid name); its id. */
    suspend fun createDeck(name: String): AnkiResult<Long> =
        write("creating the deck") {
            insert("decks", mapOf(FlashCardsContract.Deck.DECK_NAME to name))
        }.idFromUri("creating the deck")

    /**
     * Adds [notes] with all their cards in deck [deckId] (`bulkInsert` on `notes?deckId=`, the
     * only provider call that honours the deck; a plain insert uses the note type's default
     * deck). AnkiDroid returns only how many it added, no ids.
     */
    suspend fun addNotesToDeck(deckId: Long, notes: List<NewNote>): AnkiResult<Int> =
        write("adding the notes") {
            bulkInsert(
                "notes?${FlashCardsContract.Note.DECK_ID_QUERY_PARAM}=$deckId",
                notes.map { note ->
                    mapOf(
                        FlashCardsContract.Note.MID to note.modelId,
     …7813 tokens truncated…n                TimeUnit.SECONDS,
                ArrayBlockingQueue(queueCapacity),
                { r -> Thread(r, "anki-provider-${count.incrementAndGet()}").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            ).apply { allowCoreThreadTimeOut(true) }
        }

        private val json = Json { ignoreUnknownKeys = true }

        private fun isStorageNotConfigured(e: IllegalStateException): Boolean {
            val message = e.message ?: return false
            return message.contains("storage", ignoreCase = true) || message.contains("not configured", ignoreCase = true)
        }

        private fun providerError(e: Exception): String =
            "AnkiDroid returned an error: ${e.message ?: e.javaClass.simpleName}"

        /** DECK_COUNTS is `[learn, review, new]`. */
        internal fun parseCounts(raw: String): DeckCounts? = try {
            val array = json.parseToJsonElement(raw) as? JsonArray
            val values = array?.map { (it as? JsonPrimitive)?.longOrNull }
            if (values == null || values.size < 3 || values.any { it == null }) {
                null
            } else {
                DeckCounts(learn = values[0]!!, review = values[1]!!, new = values[2]!!)
            }
        } catch (_: Exception) {
            null
        }

        internal fun parseBoolean(raw: String?): Boolean =
            raw != null && (raw.equals("true", ignoreCase = true) || raw == "1")

        /** Anki joins field values (and the provider joins field names) with the unit separator. */
        internal fun splitFields(raw: String): List<String> = raw.split(FIELD_SEPARATOR)

        /** The raw tags column is space separated with sentinel spaces (`" a b "`). */
        internal fun splitTags(raw: String): List<String> = raw.split(' ', '\t', '\n', '\r', '\u000c').filter { it.isNotEmpty() }

        private const val FIELD_SEPARATOR = "\u001f"

        private fun noteOf(row: ProviderRow): NoteData? = row.long(FlashCardsContract.Note._ID)?.let { id -> noteOf(id, row) }

        private fun noteOf(id: Long, row: ProviderRow) = NoteData(
            id = id,
            modelId = row.long(FlashCardsContract.Note.MID),
            fields = row.string(FlashCardsContract.Note.FLDS)?.let(::splitFields),
            tags = row.string(FlashCardsContract.Note.TAGS)?.let(::splitTags),
            mod = row.long(FlashCardsContract.Note.MOD),
        )

        private fun cardOf(row: ProviderRow): CardData? = row.long(FlashCardsContract.Card._ID)?.let { id -> cardOf(id, row) }

        private fun cardOf(id: Long, row: ProviderRow) = CardData(
            id = id,
            noteId = row.long(CardField.NOTE_ID.column),
            ord = row.long(CardField.ORD.column)?.toInt(),
            deckId = row.long(CardField.DECK_ID.column),
            originalDeckId = row.long(CardField.ORIGINAL_DECK_ID.column),
            question = row.string(CardField.QUESTION.column),
            answer = row.string(CardField.ANSWER.column),
            type = row.long(CardField.TYPE.column)?.toInt(),
            queue = row.long(CardField.QUEUE.column)?.toInt(),
            due = row.long(CardField.DUE.column),
            interval = row.long(CardField.INTERVAL.column),
            factor = row.long(CardField.FACTOR.column),
            reps = row.long(CardField.REPS.column),
            lapses = row.long(CardField.LAPSES.column),
            stability = row.double(CardField.STABILITY.column),
            difficulty = row.double(CardField.DIFFICULTY.column),
            decay = row.double(CardField.DECAY.column),
            lastReviewSecs = row.long(CardField.LAST_REVIEW_SECS.column),
            flags = row.long(CardField.FLAGS.column)?.toInt(),
        )

        internal fun ProviderRow.long(column: String): Long? = when (val v = this[column]) {
            is Long -> v
            is Int -> v.toLong()
            is Double -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }

        internal fun ProviderRow.double(column: String): Double? = when (val v = this[column]) {
            is Double -> v
            is Float -> v.toDouble()
            is Long -> v.toDouble()
            is Int -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }

        internal fun ProviderRow.string(column: String): String? = when (val v = this[column]) {
            null -> null
            is String -> v
            is ByteArray -> String(v, Charsets.UTF_8)
            else -> v.toString()
        }

        private inline fun <T, R> ProviderCall<T>.map(transform: (T) -> R): ProviderCall<R> =
            ProviderCall(value?.let(transform), tookMs, viaClient, clientDied)
    }
}
