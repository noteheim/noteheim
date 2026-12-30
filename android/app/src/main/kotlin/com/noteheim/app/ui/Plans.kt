package com.noteheim.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noteheim.app.Account
import com.noteheim.app.ApiException
import com.noteheim.app.PLAY
import com.noteheim.app.Plans
import com.noteheim.app.Repo
import com.noteheim.app.Space
import com.noteheim.app.buy
import com.noteheim.app.formatSize
import com.noteheim.app.formatSpace
import com.noteheim.app.getAccount
import com.noteheim.app.getPlans
import com.noteheim.app.makeSpace
import com.noteheim.app.months
import com.noteheim.app.oldestFiles
import com.noteheim.app.sealedSize
import com.noteheim.app.setFull
import com.noteheim.app.waitingFiles
import kotlinx.coroutines.launch
import java.io.IOException
import java.text.DateFormat

/** Google Play allows to say where plans are, without a price or a link. */
const val ELSEWHERE = "Plans can be changed on our website."

/** Instead of [PlansDialog] in the app from Google Play. */
@Composable
fun NotInPlan(why: String, close: () -> Unit) = AlertDialog(
    close,
    confirmButton = { TextButton(close) { Text("Close", color = LocalPalette.current.link) } },
    text = {
        val reason = when (why) {
            "links" -> "Your plan doesn't include public links to files and locations."
            "live" -> "On your plan, a live location lasts up to 1 hour."
            else -> "Your plan doesn't include links that can change a checklist."
        }
        Text("$reason $ELSEWHERE", color = LocalPalette.current.ink, fontSize = 16.sp)
    },
)

/** What the plans are, drawn from plans.json. [why] is "links" if someone on the free one wanted a public link, "lists" for one that can change a checklist, and "live" for a live location of more than an hour. */
@Composable
fun PlansDialog(why: String, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val me by Repo.me.collectAsState()
    val before = remember { me?.plan }
    var plans by remember { mutableStateOf<Plans?>(null) }
    var failed by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun load() = scope.launch {
        failed = ""
        try {
            plans = getPlans()
        } catch (_: IOException) {
            failed = "The plans can't be loaded. Check your connection."
        } catch (_: ApiException) {
            failed = "The plans can't be loaded."
        }
    }
    var ask by remember { mutableStateOf<Question?>(null) }
    fun get(id: String, yearly: Boolean, agreed: Boolean = false) {
        if (busy) return
        busy = true
        failed = ""
        scope.launch {
            try {
                val page = buy(id, agreed, yearly)
                val confirm = page.confirm
                if (confirm != null) ask = Question(confirm.text, confirm.yes, danger = false) { get(id, yearly, true) }
                else page.url?.let(uri::openUri) ?: close()
            } catch (e: Exception) {
                failed = explain(e)
            }
            busy = false
        }
    }
    ask?.let { Ask(it) { ask = null } }
    LaunchedEffect(Unit) { load() }
    // Paid in the browser, and the server says so here.
    LaunchedEffect(me?.plan) {
        if (me?.plan == before) return@LaunchedEffect
        say(context, "You're on ${plans?.find(me?.plan)?.name ?: me?.plan} now")
        close()
    }

    Dialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(c.canvas).safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.back.value, "Back", tint = c.ink) }
                Text("Plans", Modifier.padding(start = 6.dp).semantics { heading() }, c.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp, 8.dp), Arrangement.spacedBy(32.dp)) {
                if (failed.isNotEmpty()) Text(failed, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, c.danger, fontSize = 15.sp)
                val all = plans
                if (all == null) {
                    if (failed.isEmpty()) Late(300) { Quiet("Loading…") } else Secondary("Try again", click = { load() })
                    return@Column
                }
                Column(arriving(), Arrangement.spacedBy(32.dp)) {
                val reason = if (why == "links") all.links else if (why == "live") all.live else if (why == "lists") all.lists else ""
                if (reason.isNotEmpty()) Text(reason, color = c.ink)
                // The offers first, the plan they have is only there to compare.
                all.plans.withIndex().sortedBy { it.value.id == me?.plan }.forEach { (i, p) ->
                    House(p, all.rows.map { it.name to it.values.getOrElse(i) { "" } }, p.id == me?.plan, me?.yearly == true, all.soon, busy) { get(p.id, it) }
                }
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (n in all.notes) Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(c.ink, fontWeight = FontWeight.SemiBold)) { append(n.title) }
                            append(" ${n.text}")
                        },
                        color = c.quiet, fontSize = 15.sp,
                    )
                    Text(all.small, color = c.quiet, fontSize = 13.sp, lineHeight = 18.sp)
                }
                }
            }
        }
    }
}

/** The logo's roof over every plan, because what it gives you is space. */
@Composable
private fun House(p: Plans.Plan, rows: List<Pair<String, String>>, mine: Boolean, yearly: Boolean, soon: String, busy: Boolean, get: (yearly: Boolean) -> Unit) {
    val c = LocalPalette.current
    val night = c.bar.luminance() < 0.5f
    val (wall, ink, soft) = when (p.id) {
        "plus" -> Triple(Marigold, OnMarigold, Color(0xFF5A4108))
        "power" -> Triple(if (night) Color(0xFF2F3A3F) else OnMarigold, Color.White, Color(0xFFA9B5B9))
        else -> Triple(c.bar, c.ink, c.quiet)
    }
    // "€0.83 a month, billed €10 a year"
    val price = (p.year?.price?.takeIf { mine && yearly } ?: p.price).substringBefore(", ")
    val billed = p.price.substringAfter(", ", "")
    Column {
        Canvas(Modifier.fillMaxWidth().aspectRatio(360f / 104)) {
            val u = size.width / 360
            drawPath(Path().apply {
                moveTo(0f, 105 * u)
                lineTo(0f, 98 * u)
                lineTo(180 * u, 18 * u)
                lineTo(360 * u, 98 * u)
                lineTo(360 * u, 105 * u)
            }, wall)
            drawLine(c.ink, Offset(4 * u, 96 * u), Offset(204 * u, 7 * u), 13 * u, StrokeCap.Round)
            drawLine(c.ink, Offset(356 * u, 96 * u), Offset(156 * u, 7 * u), 13 * u, StrokeCap.Round)
        }
        Column(Modifier.fillMaxWidth().background(wall, RoundedCornerShape(bottomStart = 18.dp, bottomEnd = 18.dp)).padding(20.dp, 8.dp, 20.dp, 12.dp)) {
            Text(p.name, Modifier.semantics { heading() }, ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                buildAnnotatedString {
                    append(price.substringBefore(' '))
                    withStyle(SpanStyle(fontSize = 17.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp)) { append(price.removePrefix(price.substringBefore(' '))) }
                },
                color = ink, fontSize = 42.sp, lineHeight = 48.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.5).sp,
            )
            if (p.year != null && !(mine && yearly)) Text(
                p.year.button, if (soon.isEmpty()) Modifier.clickable(!busy, role = Role.Button) { get(true) } else Modifier,
                ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textDecoration = if (soon.isEmpty()) TextDecoration.Underline else null,
            ) else if (billed.isNotEmpty()) Text(billed, color = ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(p.note, Modifier.padding(top = 4.dp, bottom = 14.dp), soft, fontSize = 15.sp, lineHeight = 20.sp)
            if (mine || p.id != "free" && soon.isNotEmpty()) Row(Modifier.padding(bottom = 14.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Icon((if (mine) Icons.check else Icons.clock).value, null, Modifier.size(20.dp), ink)
                Text(if (mine) "Your plan" else soon, color = ink, fontWeight = FontWeight.SemiBold)
            } else if (p.id != "free") Button(
                { get(false) }, Modifier.fillMaxWidth().padding(bottom = 14.dp).heightIn(min = 48.dp), !busy, RoundedCornerShape(12.dp),
                if (p.id == "power") ButtonDefaults.buttonColors(Color.White, OnMarigold) else ButtonDefaults.buttonColors(OnMarigold, Color.White),
            ) { Text(p.button, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            for ((name, value) in rows) {
                HorizontalDivider(color = soft.copy(alpha = 0.3f))
                Column(Modifier.fillMaxWidth().padding(vertical = 9.dp).semantics(mergeDescendants = true) {}) {
                    Text(name, color = soft, fontSize = 13.sp, lineHeight = 17.sp)
                    Text(value, color = ink, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

/** One press anywhere on it decides, so all of it is the button. */
@Composable
private fun Choice(icon: ImageVector, title: String, detail: String, busy: Boolean, marigold: Boolean = false, click: () -> Unit) {
    val c = LocalPalette.current
    val ink = if (marigold) OnMarigold else c.ink
    val soft = if (marigold) OnMarigold else c.quiet
    Row(
        Modifier.fillMaxWidth().clickable(!busy, role = Role.Button, onClick = click).alpha(if (busy) 0.5f else 1f).padding(16.dp, 14.dp),
        Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, Modifier.size(24.dp), soft)
        Column(Modifier.weight(1f)) {
            Text(title, color = ink, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(detail, Modifier.padding(top = 2.dp), soft, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
}

/** The account's space is full and a file is waiting. Nothing is deleted without one of these buttons. */
@Composable
fun FullDialog(close: () -> Unit) {
    val c = LocalPalette.current
    val uri = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val me by Repo.me.collectAsState()
    val before = remember { me?.plan }
    val files = remember { waitingFiles(Repo.outbox.value) }
    val need = remember { files.sumOf { sealedSize(it.size) } }
    var account by remember { mutableStateOf<Account?>(null) }
    var space by remember { mutableStateOf<Space?>(null) }
    var plans by remember { mutableStateOf<Plans?>(null) }
    var failed by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    suspend fun load() {
        val a = getAccount()
        space = oldestFiles(need)
        account = a
        if (!PLAY) try {
            plans = getPlans()
        } catch (_: IOException) { // the other ways work without the prices
        } catch (_: ApiException) {
        }
    }
    fun run(f: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = ""
        scope.launch {
            try {
                f()
            } catch (e: Exception) {
                failed = explain(e)
                // Something was added or deleted since the numbers were shown.
                if (e is ApiException && e.status == 409) runCatching { load() }
            }
            busy = false
        }
    }
    fun finish() {
        Repo.retryBig()
        close()
    }
    var ask by remember { mutableStateOf<Question?>(null) }
    fun get(id: String, agreed: Boolean = false): Unit = run {
        val page = buy(id, agreed)
        val confirm = page.confirm
        if (confirm != null) ask = Question(confirm.text, confirm.yes, danger = false) { get(id, true) }
        else page.url?.let(uri::openUri) ?: finish()
    }
    ask?.let { Ask(it) { ask = null } }
    LaunchedEffect(Unit) { run(::load) }
    // Paid in the browser. Repo sends the files by itself.
    LaunchedEffect(me?.plan) { if (me?.plan != before) close() }

    val a = account
    val s = space
    Dialog(close) {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.bar).verticalScroll(rememberScrollState()).smooth().padding(20.dp, 24.dp, 20.dp, 8.dp),
            Arrangement.spacedBy(14.dp),
        ) {
            Text(
                if (a == null) "Your space is full" else "Your ${formatSpace(a.space)} is full", Modifier.semantics { heading() },
                c.ink, fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp,
            )
            if (a != null && s != null) Column(arriving(), Arrangement.spacedBy(14.dp)) {
                Text((if (files.size == 1) "${files[0].name} didn't fit. It's" else "${files.size} files didn't fit. They're") + " safe on this device until you decide.", color = c.ink)
                if (a.grace != null) Quiet("${if (a.plan == "free") "Your plan has ended." else "Your files don't fit into your new plan."} You can read and download everything until ${DateFormat.getDateInstance(DateFormat.LONG).format(a.grace)}, then the oldest files are deleted.")
                val shape = RoundedCornerShape(14.dp)
                if (s.files > 0) Column(Modifier.clip(shape).background(c.field)) {
                    Choice(
                        Icons.trash.value, "Delete the ${if (s.files == 1) "oldest file" else "${s.files} oldest files"}",
                        "From ${months(s.from, s.to)}, ${formatSize(s.bytes)}. Your notes stay, with small previews. The files can't be brought back.", busy,
                    ) {
                        run {
                            makeSpace(need, s)
                            finish()
                        }
                    }
                    if (a.grace == null) {
                        HorizontalDivider(color = c.staff)
                        Choice(Icons.retry.value, "Always delete the oldest", "We won't ask again. You can change it in Settings.", busy) {
                            run {
                                setFull("always")
                                finish()
                            }
                        }
                    }
                }
                if (PLAY) {
                    if (s.files == 0) Text("There are no older files to delete. Delete the note that is waiting, or add fewer files at once.", color = c.ink)
                } else plans?.takeIf { it.soon.isEmpty() }?.after(a.plan)?.let { next ->
                    Column(Modifier.clip(shape).background(Marigold)) {
                        Choice(Icons.home.value, next.button, "${next.space} for ${next.price}, and nothing has to go.", busy, marigold = true) {
                            get(next.id)
                        }
                    }
                }
            } else if (failed.isEmpty()) Late(300) { Quiet("Loading…") }
            if (failed.isNotEmpty()) Text(failed, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, c.danger, fontSize = 15.sp)
            Row(Modifier.fillMaxWidth(), Arrangement.Center) {
                if (failed.isNotEmpty() && a == null) TextButton({ run(::load) }) { Text("Try again") }
                TextButton(close) { Text("Not now", color = c.quiet, fontSize = 16.sp) }
            }
        }
    }
}
