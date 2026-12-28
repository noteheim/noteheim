package com.noteheim.app.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noteheim.app.Message
import com.noteheim.app.NAME
import com.noteheim.app.NEW_OPTIONS
import com.noteheim.app.Names
import com.noteheim.app.NewPoll
import com.noteheim.app.OPTION
import com.noteheim.app.OPTIONS
import com.noteheim.app.Option
import com.noteheim.app.Polls
import com.noteheim.app.QUESTION
import com.noteheim.app.Repo
import com.noteheim.app.formatPoll
import com.noteheim.app.tally
import kotlin.math.roundToInt

private fun ends(context: Context, t: Long) =
    DateUtils.formatDateTime(context, t, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)

/* ---------- In the chat ---------- */

/** The same as web/src/ui/Poll.svelte with `owner`. */
@Composable
fun PollCard(note: NewPoll, m: Message, sent: Boolean, selecting: Boolean, actions: BubbleActions, stamp: @Composable () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val poll = remember(m.id) { Polls.of(m.id, note) }
    val connection by Repo.connection.collectAsState()
    LaunchedEffect(poll, connection, sent) { if (sent && connection > 0) poll.seen() }
    val s = poll.state
    val pruning = actions.pruning
    /** The results are here from the start, so it has to be said that one wants to vote. */
    var choosing by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptyList<Int>()) }
    val open = !Repo.local && !s.over && !pruning && poll.known && (s.mine == null || s.revote)
    val voting = open && choosing
    val counted = remember(s) { tally(s.options.map(Option::id), s.ballots.values, s.multiple) }
    /** Only those that are still there. */
    val chosen = picked.filter { id -> s.options.any { it.id == id } }

    val scope = rememberCoroutineScope()
    val work = remember { Work(scope) }
    var ask by remember { mutableStateOf<Question?>(null) }
    var naming by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    fun does(click: () -> Unit) = Modifier.combinedClickable(onLongClick = { actions.press(null) }) { if (selecting) actions.tap() else if (!work.busy) click() }
    fun vote(name: String) = work.run {
        poll.vote(chosen, name)
        choosing = false
    }

    Line(s.question, selecting, weight = FontWeight.SemiBold)
    val about = listOf(
        when (s.names) {
            Names.none -> "Anonymous"
            Names.owner -> "Only you see the names"
            Names.all -> ""
        },
        if (voting && s.multiple) "Choose one or more" else "",
        s.until?.let { "${if (s.over) "Ended" else "Ends"} ${ends(context, it)}" }.orEmpty(),
    ).filter { it.isNotEmpty() }.joinToString(" · ")
    if (about.isNotEmpty()) Text(about, Modifier.padding(top = 1.dp), c.quietOnNote, fontSize = 13.sp, lineHeight = 18.sp)

    AnimatedContent(voting, transitionSpec = { swap() }, label = "votes") { picking -> Column { if (picking) {
        for (o in s.options) {
            val on = o.id in chosen
            Row(
                Modifier.fillMaxWidth().then(does { picked = if (!s.multiple) listOf(o.id) else if (on) picked - o.id else picked + o.id }).semantics {
                    if (s.multiple) {
                        role = Role.Checkbox
                        toggleableState = ToggleableState(on)
                    } else {
                        role = Role.RadioButton
                        selected = on
                    }
                }.padding(vertical = 9.dp),
                Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.padding(top = 1.dp)) { Tick(on, round = !s.multiple) }
                Line(o.text, selecting, Modifier.weight(1f))
            }
        }
        if (s.adding && s.options.size < OPTIONS) Row(does { adding = true }.heightIn(min = 40.dp).padding(end = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Icon(Icons.plus.value, null, Modifier.size(20.dp), c.quietOnNote)
            Text("Add an option", color = c.quietOnNote, fontSize = 16.sp)
        }
    } else for (o in s.options) key(o.id) {
        val voters = counted.by.getValue(o.id)
        val part = if (counted.voters == 0) 0f else voters.size.toFloat() / counted.voters
        val mine = s.mine?.contains(o.id) == true
        val wrong = mine && s.right != null && s.right != o.id
        Column(Modifier.padding(top = 9.dp)) {
            Row(Modifier.semantics(mergeDescendants = true) { }, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Text("${(part * 100).roundToInt()}%", Modifier.widthIn(min = 40.dp), c.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Row(Modifier.weight(1f), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                    Line(o.text, selecting, Modifier.weight(1f, fill = false))
                    if (s.right == o.id) Icon(Icons.check.value, "Correct answer", Modifier.size(18.dp), c.ink)
                    else if (wrong) Icon(Icons.close.value, "Your vote, wrong", Modifier.size(18.dp), c.danger)
                }
                if (mine) Text("Your vote", color = c.quietOnNote, fontSize = 13.sp)
                Text("${voters.size}", Modifier.semantics { contentDescription = count(voters.size) }, c.quietOnNote, fontSize = 15.sp)
                if (pruning) IconButton({
                    val lost = if (voters.isEmpty()) "" else " and its ${if (voters.size == 1) "vote" else count(voters.size)}"
                    ask = Question("Delete \"${o.text}\"$lost?${if (voters.isEmpty()) "" else " Whoever voted only for it can vote again."}", "Delete") { work.run { poll.remove(o.id) } }
                    // The correct answer stays, and so does the last option.
                }, enabled = !work.busy && s.right != o.id && s.options.size > 1) { Icon(Icons.trash.value, "Delete ${o.text}", Modifier.size(20.dp)) }
            }
            Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(6.dp).clip(CircleShape).background(c.quietOnNote.copy(alpha = .2f))) {
                val filled by animateFloatAsState(part, tween(300))
                Box(Modifier.fillMaxWidth(filled).fillMaxHeight().background(if (wrong) c.danger else Marigold, CircleShape))
            }
            if (s.names != Names.none && voters.isNotEmpty()) {
                var limit by remember { mutableIntStateOf(5) }
                val names = remember(voters, limit) { voters.take(limit).joinToString { poll.nameOf(it) } }
                Text(names, Modifier.padding(top = 3.dp), c.quietOnNote, fontSize = 13.sp, lineHeight = 18.sp)
                if (voters.size > limit) Text("and ${voters.size - limit} more", does { limit += 100 }.padding(vertical = 6.dp), c.link, fontSize = 13.sp)
            }
        }
    } } }
    Failed(work)
    if (poll.problem.isNotEmpty() && work.failed.isEmpty()) Text(poll.problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, c.danger, fontSize = 15.sp)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        if (selecting) Unit
        else if (pruning) Do("Done", actions.pruned)
        else if (voting) {
            Primary("Vote", chosen.isEmpty() || work.busy) { if (s.names == Names.none) vote("") else naming = true }
            TextButton({ choosing = false }) { Text("Cancel", color = c.link) }
        } else if (open) Do(if (s.mine == null) "Vote" else "Change vote") {
            picked = s.mine.orEmpty()
            choosing = true
        }
        Text(if (!poll.known || voting) "" else if (counted.voters == 0) "No votes yet" else count(counted.voters), Modifier.weight(1f), c.quietOnNote, fontSize = 13.sp)
        stamp()
    }

    ask?.let { Ask(it) { ask = null } }
    if (naming) Write("Your name", s.name, if (s.names == Names.all) "Everybody who sees the results sees it next to your vote." else "Only you see it.", NAME, "Vote", KeyboardCapitalization.Words, { naming = false }, ::vote)
    if (adding) Write("New option", "", null, OPTION, "Add", KeyboardCapitalization.Sentences, { adding = false }) { text ->
        work.run {
            val id = poll.add(text)
            picked = if (poll.state.multiple) picked + id else listOf(id)
        }
    }
}

/** The usual gray can't be seen on a note. */
@Composable
private fun Do(label: String, click: () -> Unit) = Button(
    click, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 16.dp),
    colors = ButtonDefaults.buttonColors(LocalPalette.current.quietOnNote.copy(alpha = .2f), LocalPalette.current.ink),
) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.Normal) }

private fun count(votes: Int) = if (votes == 1) "1 vote" else "%,d votes".format(votes)

/** Longer texts are cut, also pasted ones. */
private fun atMost(max: Int) = InputTransformation { if (length > max) delete(max, length) }

/** One line of text in a dialog. */
@Composable
private fun Write(title: String, first: String, hint: String?, max: Int, yes: String, capitals: KeyboardCapitalization, close: () -> Unit, done: (String) -> Unit) {
    val text = remember { TextFieldState(first) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun submit() {
        if (text.text.isBlank()) return
        close()
        done(text.text.toString())
    }
    AlertDialog(
        close,
        title = { Text(title, fontSize = 20.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    text, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = title }, lineLimits = TextFieldLineLimits.SingleLine, inputTransformation = atMost(max),
                    keyboardOptions = KeyboardOptions(capitals, imeAction = ImeAction.Done), onKeyboardAction = { submit() },
                )
                if (hint != null) Text(hint, color = LocalPalette.current.quiet, fontSize = 15.sp)
            }
        },
        confirmButton = { TextButton(::submit, enabled = text.text.isNotBlank()) { Text(yes, color = if (text.text.isBlank()) LocalPalette.current.quiet else LocalPalette.current.link) } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}

/* ---------- A new one ---------- */

private const val HOUR = 3600_000L

/** What is written in the screen for a new poll. The same rules as web/src/ui/NewPoll.svelte. */
class PollEditor {
    val question = TextFieldState()
    val options = mutableStateListOf(TextFieldState(), TextFieldState())
    var right by mutableStateOf<TextFieldState?>(null)
    var anonymous by mutableStateOf(false)
    var show by mutableStateOf(true)
    var multiple by mutableStateOf(false)
    var adding by mutableStateOf(false)
    var revote by mutableStateOf(true)
    var shuffle by mutableStateOf(false)

    /** With a correct answer nobody may vote again, because they know it by then. */
    var quiz by mutableStateOf(false)
    var limit by mutableStateOf(false)
    var until by mutableStateOf((System.currentTimeMillis() / HOUR + 25) * HOUR)

    private val filled get() = options.filter { it.text.isNotBlank() }

    /** Why it can't be created yet. */
    val missing get() = when {
        question.text.isBlank() -> "Write a question first"
        filled.size < 2 -> "Write at least 2 options"
        quiz && right !in filled -> "Mark the correct option"
        limit && until <= System.currentTimeMillis() -> "The end has already passed"
        else -> null
    }

    fun poll() = NewPoll(
        question.text.toString(), filled.map { it.text.toString() }, if (anonymous) Names.none else if (show) Names.all else Names.owner,
        multiple && !quiz, adding && !quiz, revote && !quiz, shuffle, if (quiz) filled.indexOf(right) else null, until.takeIf { limit },
    )
}

@Composable
fun PollScreen(e: PollEditor, close: () -> Unit, created: (Message) -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val fields = remember(e) { HashMap<TextFieldState, FocusRequester>() }
    val keyboard = LocalSoftwareKeyboardController.current
    BackHandler(onBack = close)
    LaunchedEffect(e) { fields[e.question]?.requestFocus() }
    // There is always an empty one at the end.
    LaunchedEffect(e) { snapshotFlow { e.options.last().text.isNotBlank() && e.options.size < NEW_OPTIONS }.collect { if (it) e.options += TextFieldState() } }

    Column(Modifier.fillMaxSize().background(c.bar).pointerInput(Unit) { detectTapGestures { } }.windowInsetsPadding(WindowInsets.safeDrawing), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp, end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(close) { Icon(Icons.close.value, "Cancel") }
            Text("New poll", Modifier.weight(1f).padding(start = 6.dp).semantics { heading() }, c.ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Primary("Create") {
                val missing = e.missing
                if (missing != null) return@Primary say(context, missing)
                val body = formatPoll(e.poll())
                close()
                created(Message(Repo.send(body), body, System.currentTimeMillis()))
            }
        }
        Column(Modifier.widthIn(max = 620.dp).fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            @Composable
            fun Input(text: TextFieldState, name: String, hint: String, max: Int, next: TextFieldState?, modifier: Modifier) = OutlinedTextField(
                text, modifier.focusRequester(fields.getOrPut(text, ::FocusRequester)).semantics { contentDescription = name }, placeholder = { Text(hint, color = c.quiet) }, lineLimits = TextFieldLineLimits.SingleLine, inputTransformation = atMost(max),
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Next), // always the same, because a change restarts the keyboard and loses letters
                // By itself it would go to the button next to the text.
                onKeyboardAction = { if (next == null) keyboard?.hide() else fields[next]?.requestFocus() },
            )
            Input(e.question, "Question", "Ask a question", QUESTION, e.options[0], Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
            Text("Options", Modifier.padding(horizontal = 20.dp, vertical = 6.dp).semantics { heading() }, c.quiet, fontSize = 15.sp)
            val left by animateDpAsState(if (e.quiz) 4.dp else 16.dp, tween(180))
            Column(Modifier.smooth()) { e.options.forEachIndexed { i, option ->
                key(option) {
                    Row(arriving(still = i < 2).padding(start = left, end = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val some = option.text.isNotBlank()
                        AnimatedVisibility(e.quiz, enter = expandHorizontally(tween(180)) + fadeIn(), exit = shrinkHorizontally(tween(180)) + fadeOut()) { Box(
                            Modifier.size(48.dp).selectable(e.right === option && some, some, Role.RadioButton) { e.right = option }.semantics { contentDescription = "Option ${i + 1} is correct" }, Alignment.Center,
                        ) { Tick(e.right === option && some, some, round = true) } }
                        Input(option, "Option ${i + 1}", if (i < 2) "Option ${i + 1}" else "Add an option", OPTION, e.options.getOrNull(i + 1), Modifier.weight(1f))
                        if (some && e.options.size > 2) IconButton({ e.options.remove(option) }) { Icon(Icons.close.value, "Remove option ${i + 1}", Modifier.size(20.dp), c.quiet) }
                        else Spacer(Modifier.size(if (e.options.size > 2) 48.dp else 12.dp))
                    }
                }
            } }
            Coming(Unit.takeIf { e.quiz }) { Text("Mark the correct one.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp), c.quiet, fontSize = 15.sp) }
            Spacer(Modifier.height(8.dp))
            Toggle("Anonymous voting", "Nobody is asked for a name", e.anonymous) { e.anonymous = it }
            Toggle("Show who voted", "If off, people still give a name, but only you see it", e.show && !e.anonymous, !e.anonymous) { e.show = it }
            Toggle("Allow multiple answers", null, e.multiple && !e.quiz, !e.quiz) { e.multiple = it }
            Toggle("Allow adding options", "Voters can write their own", e.adding && !e.quiz, !e.quiz) { e.adding = it }
            Toggle("Allow revoting", "Voters can change their vote", e.revote && !e.quiz, !e.quiz) { e.revote = it }
            Toggle("Shuffle options", "Everybody gets them in another order", e.shuffle) { e.shuffle = it }
            Toggle("Set correct answer", "It's shown after voting", e.quiz) { e.quiz = it }
            Toggle("Limit duration", "Voting ends by itself", e.limit) { e.limit = it }
            Coming(Unit.takeIf { e.limit }) { Row(
                Modifier.fillMaxWidth().clickable { pickTime(context, e.until) { e.until = it } }.heightIn(min = 48.dp).padding(horizontal = 20.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
            ) {
                Icon(Icons.calendar.value, null, Modifier.size(20.dp), c.link)
                Text("Ends ${ends(context, e.until)}", color = c.link, fontSize = 16.sp)
            } }
            Text("A poll can't be edited later. You can delete options.", Modifier.padding(20.dp), c.quiet, fontSize = 15.sp)
        }
    }
}
