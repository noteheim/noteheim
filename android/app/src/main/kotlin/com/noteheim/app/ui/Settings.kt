package com.noteheim.app.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.noteheim.app.Account
import com.noteheim.app.BuildConfig
import com.noteheim.app.Device
import com.noteheim.app.Me
import com.noteheim.app.Plans
import com.noteheim.app.LinkKind
import com.noteheim.app.Link
import com.noteheim.app.Repo
import com.noteheim.app.PLAY
import com.noteheim.app.SITE
import com.noteheim.app.Target
import com.noteheim.app.Speech
import com.noteheim.app.Updates
import com.noteheim.app.addPerson as add
import com.noteheim.app.allowExact
import com.noteheim.app.changePassword as change
import com.noteheim.app.createPairCode
import com.noteheim.app.deleteAccount
import com.noteheim.app.exact
import com.noteheim.app.formatSize
import com.noteheim.app.formatSpace
import com.noteheim.app.getAccount
import com.noteheim.app.getPlans
import com.noteheim.app.allLinks
import com.noteheim.app.parseList
import com.noteheim.app.parsePlace
import com.noteheim.app.parsePoll
import com.noteheim.app.parseSnippet
import com.noteheim.app.manage
import com.noteheim.app.revokeLink
import com.noteheim.app.setFull
import io.nayuki.qrcodegen.QrCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.text.DateFormat

private enum class Page(val title: String) { Menu("Settings"), Devices("Devices"), Links("Public links"), Speech("Transcripts"), People("People"), Person("Add person"), Password("Change password"), Plan("Plan"), Leave("Delete account"), About("About") }

private const val SOURCE = "https://github.com/noteheim/noteheim"

@Composable
fun Settings(ui: Ui, signedOut: () -> Unit, setUpSync: () -> Unit, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    // Remembered, because after signing out this is still on the screen for a moment.
    val me = remember { Repo.me.value } ?: return
    val server = Repo.api.session.url
    var page by remember { mutableStateOf(if (ui.speech) Page.Speech else Page.Menu) }
    /** From which side the page comes. */
    var side by remember { mutableIntStateOf(1) }
    var devices by remember { mutableStateOf<List<Device>?>(null) }
    var people by remember { mutableStateOf<List<Me>?>(null) }
    var links by remember { mutableStateOf<List<Pair<Link, String>>?>(null) }
    var qr by remember { mutableStateOf<QrCode?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf<Question?>(null) }
    var old by remember { mutableStateOf("") }
    var fresh by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    val cloud = Repo.api.session.cloud
    var account by remember { mutableStateOf<Account?>(null) }
    var plans by remember { mutableStateOf<Plans?>(null) }
    // Changes when a plan was bought or changed in another window.
    val now by Repo.me.collectAsState()

    suspend fun attempt(f: suspend () -> Unit) {
        val from = page
        failed = ""
        try {
            f()
        } catch (e: Exception) {
            val text = explain(e)
            if (page == from) failed = text
        }
    }
    fun run(f: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            attempt(f)
            busy = false
        }
    }
    suspend fun load() {
        if (page == Page.Devices) devices = Repo.api.call<List<Device>>("GET", "/api/sessions").sortedByDescending { it.current }
        if (page == Page.Links) links = allLinks().map { l ->
            val note = Repo.find(l.message_id)
            val name = when (l.target) {
                Target.file -> note?.files?.find { it.id == l.file_id }?.name
                Target.place -> note?.let { if (parsePlace(it.body)?.live != null) "a live location" else "a location" }
                Target.poll -> note?.let { parsePoll(it)?.question ?: "a poll" }
                Target.note -> note?.let { parseSnippet(it)?.run { title.ifEmpty { "a snippet" } } ?: parseList(it)?.run { title.ifEmpty { rows.first().text } } ?: "a checklist" }
                null -> "something from a newer version"
            }
            l to (name ?: "something that isn't on this phone yet")
        }
        if (page == Page.Plan) {
            account = getAccount()
            plans = try {
                getPlans() // only for the names and prices
            } catch (e: IOException) {
                null
            }
        }
        if (page == Page.People) people = Repo.api.call("GET", "/api/users")
    }
    fun parent(p: Page) = when (p) {
        Page.Person -> Page.People
        Page.Leave -> Page.Plan
        else -> Page.Menu
    }
    fun go(to: Page) {
        side = if (to == parent(page)) -1 else 1
        page = to
        qr = null
        old = ""
        fresh = ""
        name = ""
        shown = false
        scope.launch { attempt(::load) }
    }
    fun back() = if (page == Page.Menu) close() else go(parent(page))
    fun changePassword() = run {
        change(old, fresh)
        go(Page.Menu)
        say(context, "Password changed. Other devices were signed out.")
    }
    fun addPerson() = run {
        val added = name.trim()
        add(added, fresh)
        go(Page.People)
        say(context, "Added $added")
    }
    fun signOut() {
        val out: () -> Unit = {
            close()
            signedOut()
            Repo.leave()
        }
        if (Repo.outbox.value.isEmpty()) out()
        else ask = Question("Some messages haven't been saved to the server yet and will be lost. Sign out anyway?", "Sign out", run = out)
    }

    LaunchedEffect(now?.plan) { if (page == Page.Plan) attempt(::load) }
    fun leave() = run {
        deleteAccount(old)
        close()
        signedOut()
        Repo.leave()
        say(context, "Your account and everything in it was deleted")
    }

    // The code disappears when it expires, or as soon as the other device has used it.
    LaunchedEffect(qr) {
        if (qr == null) return@LaunchedEffect
        val before = devices?.map { it.id }
        withTimeoutOrNull(300_000) {
            while (true) {
                delay(2000)
                try {
                    load()
                } catch (e: Exception) {
                    explain(e) // lets a cancellation through
                }
                val added = devices?.find { before != null && it.id !in before } ?: continue
                say(context, "${added.device.ifEmpty { "The other device" }} is signed in")
                break
            }
        }
        qr = null
    }
    BackHandler(onBack = ::back)
    ask?.let { Ask(it) { ask = null } }

    @Composable
    fun Problem() {
        if (failed.isEmpty()) return
        // Sent from the keyboard, the message could be further down than what is on the screen.
        val view = remember { BringIntoViewRequester() }
        LaunchedEffect(failed) { view.bringIntoView() }
        Text(failed, arriving().bringIntoViewRequester(view).semantics { liveRegion = LiveRegionMode.Polite }, c.danger, fontSize = 15.sp)
    }

    @Composable
    fun Waiting() = if (failed.isEmpty()) Late(300) { Quiet("Loading…") } else Secondary("Try again") { scope.launch { attempt(::load) } }

    @Composable
    fun NewPassword(label: String, go: () -> Unit) {
        Field("$label, at least 8 characters", fresh, KeyboardType.Password, ImeAction.Go, type = ContentType.NewPassword, shown = shown, go = go) { fresh = it }
        ShowPassword(shown) { shown = it }
    }

    // The empty input handler keeps taps from reaching the chat behind.
    Column(Modifier.fillMaxSize().background(c.bar).pointerInput(Unit) {}.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(::back) { Icon(Icons.back.value, "Back") }
            Text(page.title, Modifier.padding(start = 6.dp).semantics { heading() }, c.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        // Every page starts at its top.
        AnimatedContent(page, transitionSpec = { turn(side) }, contentAlignment = Alignment.TopCenter, label = "page") { page ->
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                when (page) {
                    Page.Menu -> if (Repo.local) {
                        Section("Your notes are only on this phone") {
                            Quiet("If you lose it, they are gone. With an account they are also on your other devices, encrypted so that only you can read them.")
                            Primary("Set up sync") {
                                close()
                                setUpSync()
                            }
                        }
                        Transcripts { go(Page.Speech) }
                        ExactReminders()
                        MapSwitch()
                        UpdateRows()
                        AboutItem { go(Page.About) }
                        Item("Delete all notes on this phone") {
                            ask = Question("Delete all notes and files on this phone? There is no other copy of them.", "Delete all") {
                                close()
                                signedOut()
                                Repo.leave()
                            }
                        }
                    } else {
                        Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) { Quiet("Signed in to $server as ${me.name}") }
                        if (cloud) Item("Plan", "Your space, and what happens when it's full") { go(Page.Plan) }
                        Item("Devices", "Add another device, or sign one out") { go(Page.Devices) }
                        Item("Public links", "What you shared, and revoking it") { go(Page.Links) }
                        if (me.is_admin) Item("People", "Who can use this server") { go(Page.People) }
                        Item("Change password", "Signs out your other devices") { go(Page.Password) }
                        Transcripts { go(Page.Speech) }
                        ExactReminders()
                        MapSwitch()
                        UpdateRows()
                        AboutItem { go(Page.About) }
                        Item("Sign out", click = ::signOut)
                    }

                    Page.Devices -> {
                        Section("Add another device") {
                            val code = qr
                            if (code != null) Column(arriving(), Arrangement.spacedBy(10.dp)) {
                                Qr(code)
                                Quiet("Scan it with the other device's camera. The code works once, for 5 minutes.")
                            } else {
                                Quiet("Sign in on another device by scanning a code instead of typing the address and password.")
                                Primary("Show code", busy) {
                                    run {
                                        qr = QrCode.encodeText("$server/pair#${createPairCode()}", QrCode.Ecc.MEDIUM)
                                    }
                                }
                            }
                            Problem()
                        }
                        HorizontalDivider(color = c.staff)
                        Section("Signed in") {
                            val all = devices
                            if (all == null) Waiting() else Rows(all, { it.id }) { d ->
                                val device = d.device.ifEmpty { "Unknown device" }
                                Entry(device, if (d.current) "This device" else "Last used ${seen(d.last_seen)}", "Sign out".takeUnless { d.current }, busy) {
                                    ask = Question("Sign out $device?", "Sign out") {
                                        run {
                                            Repo.api.call<Unit>("DELETE", "/api/sessions/${d.id}")
                                            load()
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Page.Links -> Section {
                        Quiet("Anyone with one of these links can open its file, location, checklist, snippet or poll without signing in. To make one, hold a note and choose \"Public link\".")
                        Problem()
                        val all = links
                        if (all?.isEmpty() == true) Text("There are no public links.", arriving(), c.ink)
                        if (all == null) Waiting() else Rows(all, { it.first.token }) { (link, name) ->
                            val what = if (link.write) if (link.target == Target.poll) "Can vote. " else "Can change it. " else if (link.target == Target.poll || link.target == Target.note) "Read-only. " else ""
                            Entry(if (link.target == Target.file) name else name.replaceFirstChar(Char::uppercase), "${what}Created ${seen(link.created_at)}", "Revoke", busy) {
                                ask = Question("Revoke the link to ${name.removeSuffix("?")}? It stops working for everyone who has it.", "Revoke") {
                                    run {
                                        revokeLink(link.file_id ?: link.message_id, link.target, if (link.write) LinkKind.write else LinkKind.read)
                                        load()
                                    }
                                }
                            }
                        }
                    }

                    Page.Speech -> {
                        val (chosen, rest) = remember(Speech.langs) { Speech.languages.partition { it.code in Speech.langs } }
                        val part = Speech.part
                        Section {
                            Quiet("Turns your voice memos into text on this phone, right after you record them. The recordings aren't sent anywhere.")
                            Rows(chosen, { it.code }) { l -> Entry(l.name, null, "Remove", busy || part != null) { Speech.remove(l.code) } }
                        }
                        HorizontalDivider(color = c.staff)
                        Section(if (part != null) "Downloading… ${(part * 100).toInt()}%" else if (chosen.isEmpty()) "Language that you speak" else "Another language that you speak") {
                            val locales = LocalConfiguration.current.locales
                            // The phone's first language that isn't there yet, or English.
                            var language by remember(Speech.langs) {
                                val spoken = locales.run { List(size()) { get(it).language.replace("nb", "no") } } + "en"
                                mutableStateOf(spoken.firstNotNullOfOrNull { s -> rest.find { it.code.split('-', '_')[0] == s } } ?: rest.first())
                            }
                            if (part != null) LinearProgressIndicator({ part }, Modifier.fillMaxWidth().height(8.dp), Marigold, c.field, drawStopIndicator = {})
                            else {
                                var open by remember { mutableStateOf(false) }
                                Box {
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.field).clickable(role = Role.DropdownList) { open = true }.heightIn(min = 52.dp).padding(horizontal = 16.dp),
                                        Arrangement.SpaceBetween, Alignment.CenterVertically,
                                    ) {
                                        Text(language.name, color = c.ink)
                                        Icon(Icons.newer.value, null, Modifier.size(20.dp), c.quiet)
                                    }
                                    DropdownMenu(open, { open = false }, Modifier.heightIn(max = 400.dp)) {
                                        for (l in rest) DropdownMenuItem({ Text(l.name, fontSize = 16.sp) }, {
                                            language = l
                                            open = false
                                        })
                                    }
                                }
                                val size = remember(language) { Speech.sizeOf(language.code) }
                                Primary(if (size > 0) "Download, ${formatSize(size)}" else "Add", busy) { run { Speech.add(language.code) } }
                                Quiet((if (size > 0) "It comes from GitHub, which sees your IP address." else "It's already on this phone.") + if (chosen.isEmpty()) " After that it works without the internet." else "")
                            }
                            Problem()
                        }
                    }

                    Page.People -> Section {
                        Quiet("Everyone has their own private notes.")
                        Problem()
                        val all = people
                        if (all == null) Waiting() else Rows(all, { it.id }) { p ->
                            Entry(p.name, "Admin".takeIf { p.is_admin }, "Remove".takeUnless { p.id == me.id }, busy) {
                                ask = Question("Remove ${p.name} and delete all their notes and files?", "Remove") {
                                    run {
                                        Repo.api.call<Unit>("DELETE", "/api/users/${p.id}")
                                        load()
                                    }
                                }
                            }
                        }
                        if (all != null) Box(arriving()) { Primary("Add person") { go(Page.Person) } }
                    }

                    Page.Person -> Section {
                        val ready = name.isNotBlank() && fresh.length >= 8
                        Quiet("They sign in at $server with this name and password.")
                        Field("Name", name, KeyboardType.Text, ImeAction.Next, focus = true) { name = it }
                        NewPassword("Password") { if (ready) addPerson() }
                        Primary("Add person", busy || !ready, ::addPerson)
                        Problem()
                    }

                    Page.Plan -> {
                        val a = account
                        if (a == null) Section {
                            Problem()
                            Waiting()
                        } else Column(arriving()) {
                            val plan = plans?.find(a.plan)
                            val more = plans?.after(a.plan)
                            Section(if (plan == null) a.plan else if (PLAY || a.plan == "free") plan.name else "${plan.name}, ${plan.year?.price?.takeIf { a.yearly } ?: plan.price}") {
                                LinearProgressIndicator({ (a.used.toFloat() / a.space).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(8.dp), if (a.used > a.space * .9) c.danger else Marigold, c.field, drawStopIndicator = {})
                                if (!PLAY && a.used > a.space * .9 && more != null) Quiet("You've used ${formatSpace(a.used)} of ${formatSpace(a.space)}. ${more.name} gives you ${more.space} for ${more.price}.")
                                else Quiet("${formatSize(a.used)} of ${formatSpace(a.space)} used")
                                if (a.grace != null) Text("${if (a.plan == "free") "Your plan has ended." else "Your files don't fit into your new plan."} You can read and download everything until ${longDate(a.grace)}. Then the oldest files are deleted until the rest fits, and your notes stay.", color = c.danger, fontSize = 15.sp)
                                else if (a.until != null) Quiet("${if (a.renews) "Renews" else "Ends"} on ${longDate(a.until)}")
                                if (PLAY) Quiet(ELSEWHERE) else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (a.plan != "power") Primary("Get more space") { ui.plans = "" } else Secondary("See plans") { ui.plans = "" }
                                    if (a.paid) Secondary("Manage payments", busy) { run { manage()?.let(uri::openUri) } }
                                }
                                Problem()
                            }
                            HorizontalDivider(color = c.staff)
                            Section("When your space is full") {
                                for ((value, label) in listOf("ask" to "Ask me", "always" to "Delete the oldest files")) {
                                    Row(
                                        Modifier.fillMaxWidth().selectable(a.full == value, !busy, Role.RadioButton) {
                                            run {
                                                setFull(value)
                                                account = a.copy(full = value)
                                            }
                                        }.heightIn(min = 48.dp),
                                        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                                    ) {
                                        RadioButton(a.full == value, null)
                                        Text(label, color = c.ink)
                                    }
                                }
                                Quiet(if (a.full == "always") "Your notes stay, with small previews of the files. Deleted files can't be brought back." else "New files wait on your device until you decide.")
                            }
                            Item("Delete account") { go(Page.Leave) }
                        }
                    }

                    Page.Leave -> Section {
                        Quiet("This deletes all your notes and files from Noteheim and from this phone, and signs out your other devices.${if (account?.paid == true) " Your plan is cancelled too and the rest of it isn't paid back." else ""} It can't be undone.")
                        Field("Password", old, KeyboardType.Password, ImeAction.Done, type = ContentType.Password, focus = true) { old = it }
                        TextButton(::leave, enabled = !busy && old.isNotEmpty()) { Text("Delete my account", color = c.danger, fontSize = 16.sp) }
                        Problem()
                    }

                    Page.About -> {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
                            Logo(72.dp)
                            Text("Noteheim", Modifier.padding(top = 8.dp), c.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            Quiet("A chat with yourself, on every device")
                            SelectionContainer { Quiet("Version ${BuildConfig.VERSION_NAME}") }
                            Quiet("© PoppyCake s. r. o.")
                        }
                        if (PLAY) Item("Privacy policy", "What we do with your data") { uri.openUri("$LEGAL/privacy") }
                        else Item("Website", SITE.substringAfter("://")) { uri.openUri(SITE) }
                        Item("License", "GPL-3.0, free software without any warranty") { uri.openUri("$SOURCE/blob/main/LICENSE") }
                        Item("Source code", SOURCE.substringAfter("://")) { uri.openUri(SOURCE) }
                        Item("Report a problem", "Opens the issues on GitHub") { uri.openUri("$SOURCE/issues") }
                    }

                    Page.Password -> Section {
                        val ready = old.isNotEmpty() && fresh.length >= 8
                        Field("Current password", old, KeyboardType.Password, ImeAction.Next, type = ContentType.Password, focus = true) { old = it }
                        NewPassword("New password") { if (ready) changePassword() }
                        Quiet("Your other devices will be signed out.")
                        Primary("Change password", busy || !ready, ::changePassword)
                        Problem()
                    }
                }
            }
        }
    }
}

/** A row of the menu. Without a [detail] it does something right away, instead of opening a page. */
@Composable
private fun Item(title: String, detail: String? = null, click: () -> Unit) {
    val c = LocalPalette.current
    HorizontalDivider(color = c.staff)
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = click).heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (detail == null) c.danger else c.ink)
            if (detail != null) Text(detail, color = c.quiet, fontSize = 13.sp)
        }
        if (detail != null) Icon(Icons.next.value, null, Modifier.size(20.dp), c.quiet)
    }
}

@Composable
private fun Transcripts(open: () -> Unit) =
    Item("Transcripts", if (Speech.langs.isEmpty()) "Off. Turns memos into text on this phone" else "On for ${Speech.languages.filter { it.code in Speech.langs }.joinToString { it.name }}", open)

@Composable
private fun AboutItem(open: () -> Unit) = Item("About", "Version ${BuildConfig.VERSION_NAME}, license and source code", open)

@Composable
private fun UpdateRows() {
    val c = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val mine = "You have version ${BuildConfig.VERSION_NAME}"
    if (remember { Updates.byStore(context) }) return Item("Updates", "$mine. Opens Google Play") { uri.openUri("https://play.google.com/store/apps/details?id=${context.packageName}") }
    if (!remember { Updates.possible(context) }) return
    val found by Updates.found.collectAsState()
    val updating by Updates.busy.collectAsState()
    var checking by remember { mutableStateOf(false) }
    /** What the last check by hand came to. */
    var answer by remember { mutableStateOf(mine) }
    HorizontalDivider(color = c.staff)
    Box(Modifier.heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, Alignment.Center) {
        val newer = found
        val detail = if (checking) "Checking…" else if (newer != null) "Noteheim ${newer.version} is here, you have ${BuildConfig.VERSION_NAME}" else answer
        Entry("Updates", detail, if (updating) "Updating…" else if (newer != null) "Update" else "Check now", checking || updating, main = newer != null) {
            if (newer != null) return@Entry Repo.update()
            scope.launch {
                checking = true
                val shown = launch { delay(600) } // An answer that comes at once looks as if nothing has happened.
                answer = try {
                    Updates.checkNow(context)
                    "You have the newest version, ${BuildConfig.VERSION_NAME}"
                } catch (_: IOException) {
                    "The check didn't work. Are you online?"
                }
                shown.join()
                checking = false
            }
        }
    }
    var on by remember { mutableStateOf(Updates.on(context)) }
    Toggle("Check for updates automatically", "Once a day. Update checks send anonymous stats", on) {
        on = it
        answer = mine
        scope.launch { Updates.switch(context, it) }
    }
}

/** Only while they can ring late. */
@Composable
private fun ExactReminders() {
    val context = LocalContext.current
    var punctual by remember { mutableStateOf(exact(context)) }
    LifecycleResumeEffect(Unit) {
        punctual = exact(context) // back from the settings of the phone
        onPauseOrDispose { }
    }
    if (!punctual) Item("Reminders", "Can ring late. Allow alarms to get them on time") { allowExact(context) }
}

@Composable
private fun MapSwitch() {
    val context = LocalContext.current
    Toggle("Show maps right away", if (Maps.always) "OpenFreeMap sees your IP address and the area of the map" else "Only after you tap one", Maps.always) { Maps.set(context, it) }
}

@Composable
fun Toggle(title: String, detail: String?, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    val c = LocalPalette.current
    HorizontalDivider(color = c.staff)
    Row(Modifier.fillMaxWidth().toggleable(on, enabled, Role.Switch, onValueChange = change).heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) c.ink else c.quiet)
            if (detail != null) Text(detail, color = c.quiet, fontSize = 13.sp)
        }
        // The whole row is what gets pressed.
        Switch(on, null, enabled = enabled, colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Marigold))
    }
}

fun seen(at: Long): String {
    val now = System.currentTimeMillis()
    if (now - at < DateUtils.MINUTE_IN_MILLIS) return "just now"
    return DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

class Question(val text: String, val yes: String, val danger: Boolean = true, val run: () -> Unit)

@Composable
fun Ask(q: Question, close: () -> Unit) = AlertDialog(
    close,
    confirmButton = {
        TextButton({
            close()
            q.run()
        }) { Text(q.yes, color = if (q.danger) LocalPalette.current.danger else LocalPalette.current.link) }
    },
    dismissButton = { TextButton(close) { Text("Cancel") } },
    text = { Text(q.text, color = LocalPalette.current.ink, fontSize = 16.sp) },
)

@Composable
private fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().smooth().padding(horizontal = 20.dp, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
        if (title != null) Text(title, color = LocalPalette.current.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        content()
    }

private fun longDate(at: Long) = DateFormat.getDateInstance(DateFormat.LONG).format(at)

@Composable
fun ShowPassword(shown: Boolean, change: (Boolean) -> Unit) =
    Row(Modifier.toggleable(shown, role = Role.Checkbox, onValueChange = change).heightIn(min = 48.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Checkbox(shown, null)
        Text("Show password", color = LocalPalette.current.ink)
    }

@Composable
fun Quiet(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = LocalPalette.current.quiet, fontSize = 15.sp)

@Composable
fun Secondary(label: String, disabled: Boolean = false, modifier: Modifier = Modifier, side: Dp = 16.dp, click: () -> Unit) = Button(
    click,
    modifier,
    enabled = !disabled,
    shape = RoundedCornerShape(12.dp),
    colors = ButtonDefaults.buttonColors(LocalPalette.current.field, LocalPalette.current.ink),
    contentPadding = PaddingValues(horizontal = side),
) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.Normal, textAlign = TextAlign.Center) }

@Composable
fun Entry(title: String, detail: String?, action: String?, busy: Boolean, main: Boolean = false, run: () -> Unit) {
    val c = LocalPalette.current
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.ink)
            if (detail != null) Text(detail, color = c.quiet, fontSize = 13.sp)
        }
        if (action != null) if (main) Primary(action, busy, run) else Secondary(action, busy, click = run)
    }
}

@Composable
private fun Qr(code: QrCode) = Canvas(Modifier.size(220.dp).semantics { contentDescription = "Code to scan with another device" }) {
    drawRect(Color.White)
    val cell = size.width / (code.size + 4)
    for (y in 0 until code.size) for (x in 0 until code.size) {
        if (code.getModule(x, y)) drawRect(Color.Black, Offset((x + 2) * cell, (y + 2) * cell), Size(cell + .5f, cell + .5f))
    }
}
