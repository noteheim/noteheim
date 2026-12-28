package com.noteheim.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.IOException
import kotlin.random.Random

/*
 * Polls. The same as poll.ts, polls.svelte.ts and ownpoll.ts in web/src/lib, which explain them. The links open in the
 * browser, so there is only the side of the account here.
 */

/** Who sees who voted. With [none] nobody is asked for a name. */
enum class Names { all, owner, none }

data class NewPoll(
    val question: String,
    val options: List<String>,
    val names: Names = Names.all,
    val multiple: Boolean = false,
    val adding: Boolean = false,
    val revote: Boolean = false,
    val shuffle: Boolean = false,
    /** The correct option, counted from 0. */
    val right: Int? = null,
    /** The end, in ms. */
    val until: Long? = null,
)

const val QUESTION = 300
const val OPTION = 100
const val NAME = 40
const val NEW_OPTIONS = 12
const val OPTIONS = 30

private val SETTINGS = Regex("""#poll names=(all|owner|none)( multiple)?( add)?( revote)?( shuffle)?(?: right=([0-9]{1,2}))?(?: until=([0-9]{13}))?""")

fun parsePoll(body: String): NewPoll? {
    if ("\n#poll " !in body) return null // most notes
    val lines = body.split("\n")
    val options = lines.subList(1, lines.lastIndex)
    val (names, multiple, adding, revote, shuffle, right, until) = SETTINGS.matchEntire(lines.last())?.destructured ?: return null
    if (lines[0].isEmpty() || options.isEmpty() || !options.all { it.length > 2 && it.startsWith("○ ") } || (right.toIntOrNull() ?: 0) >= options.size) return null
    return NewPoll(
        lines[0], options.map { it.substring(2) }, Names.valueOf(names), multiple.isNotEmpty(), adding.isNotEmpty(), revote.isNotEmpty(), shuffle.isNotEmpty(),
        right.toIntOrNull(), until.toLongOrNull(),
    )
}

fun parsePoll(m: Message) = if (m.files.isEmpty()) parsePoll(m.body) else null

private val SPACE = Regex("""[\s\p{Z}]+""")

/** On one line, also when somebody else has written it. */
fun oneLine(s: String, max: Int): String {
    val line = s.replace(SPACE, " ").trim()
    return if (line.codePointCount(0, line.length) <= max) line else line.substring(0, line.offsetByCodePoints(0, max))
}

fun formatPoll(p: NewPoll) = buildString {
    appendLine(oneLine(p.question, QUESTION))
    for (o in p.options) appendLine("○ ${oneLine(o, OPTION)}")
    append("#poll names=${p.names}")
    if (p.multiple) append(" multiple")
    if (p.adding) append(" add")
    if (p.revote) append(" revote")
    if (p.shuffle) append(" shuffle")
    if (p.right != null) append(" right=${p.right}")
    if (p.until != null) append(" until=${p.until}")
}

/* ---------- Counting ---------- */

/** What strangers have written can be anything. */
fun choices(e: JsonElement?): List<Int> = (e as? JsonArray).orEmpty().mapNotNull { c ->
    (c as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.let { d -> d.toInt().takeIf { it.toDouble() == d } }
}

/** The part of a vote that counts. The rest is for options that were deleted since then, or nonsense. */
fun valid(choices: List<Int>, options: List<Int>, multiple: Boolean): List<Int> =
    choices.distinct().filter { it in options }.let { if (multiple) it else it.take(1) }

class Ballot(val choices: List<Int>, /** Still encrypted, because most names are never shown. */ val name: String? = null)

/** Who voted for each option, and how many have voted for any. */
class Tally(val by: Map<Int, List<Ballot>>, val voters: Int)

fun tally(options: List<Int>, ballots: Collection<Ballot>, multiple: Boolean): Tally {
    val by = options.associateWith { ArrayList<Ballot>() }
    var voters = 0
    for (b in ballots) {
        val choices = valid(b.choices, options, multiple)
        if (choices.isNotEmpty()) voters++
        for (c in choices) by.getValue(c) += b
    }
    return Tally(by, voters)
}

/* ---------- While they run ---------- */

@Serializable data class PollPart(val id: Int, val data: String, val name: String? = null)
@Serializable data class PollMine(val data: String, val name: String? = null)

/** What the server says about a poll, see server/src/polls.rs. */
@Serializable data class PollView(
    /** Of the note, only in live updates. */
    val id: String = "",
    val data: String,
    val names: Names,
    val adding: Boolean,
    val revote: Boolean,
    val until: Long? = null,
    val over: Boolean,
    /** Goes up with every change. */
    val version: Long,
    /** The version when an option was deleted the last time. */
    val removed: Long,
    val options: List<PollPart>,
    val answer: String? = null,
    /** [ballots] are those that have changed after this version. */
    val since: Long,
    val ballots: List<PollPart>,
    /** Not in live updates, and neither are the links. */
    val mine: PollMine? = null,
    val read: String? = null,
    val write: String? = null,
)

@Serializable data class PollAnswer(val poll: PollView? = null)

class Option(val id: Int, val text: String)

data class PollState(
    val question: String,
    val options: List<Option>,
    val names: Names,
    val multiple: Boolean,
    val adding: Boolean,
    val revote: Boolean,
    val right: Int?,
    val until: Long?,
    val over: Boolean,
    val version: Long = 0,
    val removed: Long = 0,
    val ballots: Map<Int, Ballot> = emptyMap(),
    /** The vote of this account. */
    val mine: List<Int>? = null,
    val name: String = "",
    val read: String? = null,
    val write: String? = null,
)

/** On the main thread only, like [Repo]. The server gets the poll when it's needed there the first time. */
class Poll(private val id: String, private val note: NewPoll) {
    var state by mutableStateOf(note.run { PollState(question, options.mapIndexed(::Option), names, multiple, adding, revote, right, until, until != null && until <= System.currentTimeMillis()) })
        private set

    /** The server has said something about it. */
    var known by mutableStateOf(false)
        private set

    /** Why it doesn't. */
    var problem by mutableStateOf("")
        private set

    private val notes = Notes(shareKey(Repo.api.session.key, id))
    private fun text(about: String, data: String?, max: Int) = oneLine((notes.openPart(about, data) as? JsonPrimitive)?.contentOrNull.orEmpty(), max)
    fun nameOf(b: Ballot) = text("name", b.name, NAME).ifEmpty { "Somebody" }

    private var ending: Job? = null

    private fun take(v: PollView?, live: Boolean = false) {
        known = true
        val old = state
        if (v == null || v.version < old.version) return
        val about = notes.openPart("poll", v.data) as? JsonObject
        val multiple = (about?.get("multiple") as? JsonPrimitive)?.booleanOrNull ?: note.multiple
        val options = v.options.map { Option(it.id, text("option", it.data, OPTION).ifEmpty { "?" }) }
        val ballots = LinkedHashMap(if (v.since > 0) old.ballots else emptyMap())
        for (b in v.ballots) ballots[b.id] = Ballot(choices(notes.openPart("vote", b.data)), b.name)
        val next = old.copy(
            question = (about?.get("question") as? JsonPrimitive)?.contentOrNull?.let { oneLine(it, QUESTION) } ?: note.question,
            options = options, names = v.names, multiple = multiple, adding = v.adding, revote = v.revote,
            right = (notes.openPart("answer", v.answer) as? JsonPrimitive)?.doubleOrNull?.toInt(),
            until = v.until, over = v.over, version = v.version, removed = v.removed, ballots = ballots,
        )
        state = if (live) next else next.copy(
            mine = v.mine?.let { valid(choices(notes.openPart("vote", it.data)), options.map(Option::id), multiple) },
            name = text("name", v.mine?.name, NAME), read = v.read, write = v.write,
        )
        ending?.cancel()
        // Not all at once, and again if the clock here is ahead.
        if (v.until != null && !v.over) ending = Polls.scope.launch {
            delay(maxOf(v.until - System.currentTimeMillis(), 0) + Random.nextLong(500, 2500))
            reload()
        }
    }

    /** A live update. */
    fun got(v: PollView) {
        if (v.version <= state.version) return
        // There are only the newest votes in it, and after an option was deleted all of them are needed.
        if (v.removed != state.removed || v.since > state.version) reload() else take(v, live = true)
    }

    private suspend fun request(method: String, path: String = "", vararg body: Pair<String, Any?>): PollView? = try {
        Repo.api.call<PollAnswer>(method, "/api/messages/$id/poll$path", if (body.isEmpty()) null else obj(*body)).poll
    } catch (e: ApiException) {
        if (e.status == 404 || e.status == 405) throw ApiException(e.status, "Your server is too old for polls. Update it first.")
        throw e
    }

    suspend fun load() = take(request("GET", "?since=${state.version}"))

    private var loading: Job? = null
    private var again = false

    /** Once more if something happens meanwhile. Without a connection the next one does it, see [seen]. */
    private fun reload() {
        again = true
        if (loading?.isActive == true) return
        loading = Polls.scope.launch {
            while (again) {
                again = false
                val refused = try {
                    load()
                    problem = ""
                    continue
                } catch (e: ApiException) {
                    e.message!!.takeIf { e.status < 500 && e.status != 429 }
                } catch (_: IOException) {
                    null
                }
                if (refused != null) problem = refused
                else if (Repo.front.value && Repo.online.value) {
                    delay(Random.nextLong(5000, 10_000))
                    again = true
                }
            }
        }
    }

    private var connection = 0

    /** It's on the screen. After that the server says what has changed, for as long as the connection lasts. */
    fun seen() {
        if (connection == Repo.connection.value) return
        connection = Repo.connection.value
        loading?.cancel()
        reload()
    }

    fun forget() {
        loading?.cancel()
        ending?.cancel()
    }

    private suspend fun start() {
        if (state.version > 0) return
        val about = JsonObject(mapOf("question" to JsonPrimitive(note.question), "multiple" to JsonPrimitive(note.multiple), "shuffle" to JsonPrimitive(note.shuffle)))
        take(request(
            "PUT", "", "data" to notes.sealPart("poll", about), "names" to note.names, "adding" to note.adding, "revote" to note.revote, "until" to note.until,
            "options" to note.options.map { notes.sealPart("option", JsonPrimitive(it)) }, "answer" to note.right?.let { notes.sealPart("answer", JsonPrimitive(it)) },
        ))
    }

    /** Does something that the server may refuse because of what has changed in the meantime. */
    private suspend fun change(method: String, path: String, vararg body: Pair<String, Any?>) = try {
        take(request(method, path, *body, "since" to state.version))
    } catch (e: ApiException) {
        if (e.status == 403) reload()
        if (e.status != 409) throw e
        take(e.extra.poll)
        throw ApiException(409, "An option was deleted in the meantime. Please choose again.")
    }

    suspend fun vote(choices: List<Int>, name: String) {
        start()
        val named = if (state.names == Names.none) null else notes.sealPart("name", JsonPrimitive(oneLine(name, NAME)))
        change("PUT", "/vote", "data" to notes.sealPart("vote", JsonArray(choices.map(::JsonPrimitive))), "name" to named, "removed" to state.removed)
    }

    /** Returns its id. */
    suspend fun add(text: String): Int {
        start()
        change("POST", "/options", "data" to notes.sealPart("option", JsonPrimitive(oneLine(text, OPTION))))
        return state.options.maxOf { it.id }
    }

    suspend fun remove(option: Int) {
        start()
        while (true) {
            val s = state
            val left = s.options.map(Option::id) - option
            // Whoever voted only for this one can vote again.
            val empty = s.ballots.filterValues { option in it.choices && valid(it.choices, left, s.multiple).isEmpty() }.keys.toList()
            try {
                return take(request("DELETE", "/options/$option", "version" to s.version, "ballots" to empty, "since" to s.version))
            } catch (e: ApiException) {
                if (e.status != 409) throw e
                take(e.extra.poll) // somebody has voted in the meantime
            }
        }
    }

    suspend fun link(kind: LinkKind) {
        start()
        take(request("PUT", "/$kind"))
    }

    /** The votes stay. */
    suspend fun unlink(kind: LinkKind) = take(request("DELETE", "/$kind"))
}

object Polls {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val all = HashMap<String, Poll>()

    fun of(id: String, note: NewPoll) = all.getOrPut(id) { Poll(id, note) }
    fun heard(polls: List<PollView>) = polls.forEach { all[it.id]?.got(it) }

    fun forget() {
        all.values.forEach(Poll::forget)
        all.clear()
    }
}
