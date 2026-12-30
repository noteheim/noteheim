package com.noteheim.app.ui

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.noteheim.app.ApiException
import com.noteheim.app.CLOUD
import com.noteheim.app.CodeKind
import com.noteheim.app.Device
import com.noteheim.app.NOBODY
import com.noteheim.app.PLAY
import com.noteheim.app.R
import com.noteheim.app.Repo
import com.noteheim.app.SITE
import com.noteheim.app.Session
import com.noteheim.app.claim
import com.noteheim.app.resetPassword
import com.noteheim.app.sendCode
import com.noteheim.app.signIn
import com.noteheim.app.status
import com.noteheim.app.tryCode
import com.noteheim.app.withScheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** What to tell the user when a request failed. */
fun explain(e: Exception): String = when (e) {
    is CancellationException -> throw e
    is ApiException -> e.message!!
    is IllegalArgumentException -> "This isn't a valid address."
    else -> if (Repo.api.session.cloud) "Noteheim can't be reached. Check your connection." else "The server can't be reached. Check the address and your connection."
}

/** Account is the name and password. Email, Code and Password create an account in the cloud or reset its password. */
private enum class Step { Welcome, Server, Account, Email, Code, Password, Devices }

@Composable
fun SignIn(link: PairLink?, dismiss: () -> Unit, done: () -> Unit) {
    val c = LocalPalette.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val saved = Repo.api.session
    var url by rememberSaveable { mutableStateOf(if (saved.cloud) "" else saved.url) }
    var name by rememberSaveable { mutableStateOf(Repo.me.value?.name.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    /** Somebody new, or somebody whose notes are only here. Everyone else goes straight to where they were signed in. */
    var step by rememberSaveable { mutableStateOf(if (saved.url.isEmpty() || Repo.local || saved.cloud && Repo.me.value == null) Step.Welcome else if (saved.cloud) Step.Account else Step.Server) }
    var cloud by rememberSaveable { mutableStateOf(saved.cloud) }
    var goal by rememberSaveable { mutableStateOf(CodeKind.signup) }
    var setup by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var locked by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    /** Set while the website checks that this isn't a robot. */
    var checking by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var devices by remember { mutableStateOf<List<Device>>(emptyList()) }
    var instead by remember { mutableStateOf<(Long) -> Unit>({}) }
    var ask by remember { mutableStateOf<Question?>(null) }

    /** From which side the next step comes. */
    var side by remember { mutableIntStateOf(1) }
    fun go(to: Step) {
        side = if (to < step) -1 else 1
        step = to
        error = ""
        code = ""
        locked = false
    }

    fun run(f: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        locked = false
        scope.launch {
            try {
                f()
            } catch (e: Exception) {
                error = explain(e)
                locked = (e as? ApiException)?.extra?.locked == true
            }
            busy = false
        }
    }

    fun useServer(address: String) {
        // Only the address changes here. The account and its key stay known, in case someone else signs in.
        Repo.api.session = Repo.api.session.copy(url = address, token = "", cloud = false)
    }

    /** The server decides what the next step looks like. */
    suspend fun check() {
        val s = status()
        setup = s.needs_setup
        cloud = s.cloud
    }
    fun useCloud(next: () -> Unit) = run {
        useServer(CLOUD)
        cloud = true
        check()
        next()
    }
    fun connect() = run {
        val address = withScheme(url)
        useServer(address)
        url = address
        check()
        go(Step.Account)
    }

    /** With too many devices, the person chooses one to sign out and it is tried again. */
    suspend fun enter(f: suspend (Long?) -> Unit) {
        try {
            f(null)
            return done()
        } catch (e: ApiException) {
            devices = e.extra.devices ?: throw e
        }
        go(Step.Devices)
        instead = { id ->
            run {
                f(id)
                done()
            }
        }
    }
    suspend fun human(): String {
        val human = CompletableDeferred<String>()
        checking = human
        val token = try {
            human.await()
        } finally {
            checking = null
        }
        return token.ifEmpty { throw ApiException(0, "The check for robots couldn't be loaded. Check your connection.") }
    }
    /** After too many wrong passwords, also those of somebody else, the cloud asks for the check. */
    suspend fun login(first: Boolean = false, empty: Boolean = false) = enter {
        try {
            signIn(name, password, first, replace = it, empty = empty)
        } catch (e: ApiException) {
            if (!e.extra.human) throw e
            signIn(name, password, first, replace = it, empty = empty, human = human())
        }
    }
    fun submit() = run { login(setup) }
    fun startEmpty() {
        ask = Question("Delete the notes and files in your account? Without a device that can open them they can't be read anymore.", "Delete all") {
            run { login(empty = true) }
        }
    }

    suspend fun send() = sendCode(goal, name, human())
    fun email() = run {
        send()
        go(Step.Code)
    }
    fun code() = run {
        tryCode(goal, name, code)
        password = ""
        side = 1
        step = Step.Password // the code is needed once more
    }
    fun choose() = run {
        if (goal == CodeKind.signup) {
            signIn(name, password, true, code)
            done()
        } else {
            resetPassword(name, code, password)
            go(Step.Account)
            login()
        }
    }

    fun claimHere(replace: Long?): suspend () -> Unit = {
        val before = Repo.api.session
        useServer(link!!.server.trimEnd('/'))
        try {
            claim(link.code, replace)
        } catch (e: Exception) {
            Repo.api.session = before
            throw e
        }
    }

    // This screen can be here before the account is forgotten, after signing out or deleting it.
    LaunchedEffect(Unit) {
        Repo.me.drop(1).collect {
            if (it != null || busy || !cloud || step != Step.Account) return@collect
            name = ""
            go(Step.Welcome)
        }
    }
    // A server of your own from before: straight to the name and password.
    LaunchedEffect(Unit) { if (link == null && step == Step.Server) connect() }
    BackHandler(link != null || step != Step.Welcome || Repo.local) {
        when {
            busy && checking == null -> {}
            checking != null -> checking!!.complete("")
            link != null || step == Step.Welcome -> dismiss()
            step == Step.Password -> go(Step.Email)
            step == Step.Code -> go(Step.Email)
            step == Step.Devices || step == Step.Email && goal == CodeKind.reset -> go(Step.Account)
            step == Step.Account && !cloud -> go(Step.Server)
            else -> go(Step.Welcome)
        }
    }
    ask?.let { Ask(it) { ask = null } }

    @Composable
    fun Email() = Field("E-mail", name, KeyboardType.Email, if (step == Step.Email) ImeAction.Go else ImeAction.Next, type = ContentType.Username, focus = name.isEmpty(), go = ::email) { name = it }

    @Composable
    fun Link(text: String, click: () -> Unit) = TextButton(click, enabled = !busy) { Text(text) }

    Box(Modifier.fillMaxSize().background(c.bar).safeDrawingPadding().verticalScroll(rememberScrollState()), Alignment.Center) {
        Column(Modifier.widthIn(max = 380.dp).fillMaxWidth().smooth().padding(24.dp), Arrangement.spacedBy(16.dp)) {
            Logo(72.dp)
            AnimatedContent(step, transitionSpec = { turn(side) }, label = "step") { step -> Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
            val title = when {
                step == Step.Devices -> "Too many devices"
                link != null -> "Noteheim"
                step == Step.Account && setup -> "Create your account"
                step == Step.Account && cloud -> "Sign in"
                step == Step.Email -> if (goal == CodeKind.signup) "Create free account" else "Forgot password"
                step == Step.Code -> "Check your e-mail"
                step == Step.Password -> if (goal == CodeKind.signup) "Choose a password" else "Choose a new password"
                else -> "Noteheim"
            }
            Text(title, Modifier.semantics { heading() }, c.ink, fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold)
            when {
                step == Step.Devices -> {
                    Text("Your plan has ${devices.size}. Choose one to sign out, and this one takes its place.", color = c.quiet)
                    for (d in devices) Entry(d.device.ifEmpty { "Unknown device" }, "Last used ${seen(d.last_seen)}", "Sign out", busy) { instead(d.id) }
                    Link("Back") { go(if (link != null) Step.Welcome else Step.Account) }
                }
                link != null -> {
                    Text("Sign in to ${link.server} on this phone?", color = c.quiet)
                    Primary("Sign in", busy) { run { enter { claimHere(it)() } } }
                    TextButton(dismiss) { Text("Cancel") }
                }
                step == Step.Welcome -> {
                    Text("End-to-end encrypted notes on all your devices", color = c.quiet)
                    if (Repo.local) Text("The notes on this phone will be added to your account.", color = c.quiet)
                    Primary("Create free account", busy) {
                        useCloud {
                            goal = CodeKind.signup
                            go(Step.Email)
                        }
                    }
                    Secondary("Sign in", busy) { useCloud { go(Step.Account) } }
                    Column {
                        Link("Use my own server") {
                            cloud = false
                            go(Step.Server)
                        }
                        if (Repo.local) Link("Back to my notes", dismiss)
                        else if (Repo.me.value == null) Link("Use without an account") {
                            run {
                                Repo.signedIn(Session(me = NOBODY))
                                done()
                            }
                        }
                    }
                }
                step == Step.Server -> {
                    if (Repo.local) Text("The notes on this phone will be added to your account on the server.", color = c.quiet)
                    Field("Server address", url, KeyboardType.Uri, ImeAction.Go, "notes.example.com", go = ::connect) { url = it }
                    Primary("Continue", busy || url.isBlank(), ::connect)
                    Link("Back") { go(Step.Welcome) }
                }
                step == Step.Account -> {
                    if (setup) Text("This is the first account on this server. You can add more people later in Settings.", color = c.quiet)
                    if (cloud) Email() else Field("Name", name, KeyboardType.Text, ImeAction.Next, type = ContentType.Username) { name = it }
                    Field(
                        "Password", password, KeyboardType.Password, ImeAction.Go, go = ::submit,
                        type = if (setup) ContentType.NewPassword else ContentType.Password,
                    ) { password = it }
                    Primary(if (setup) "Create account" else "Sign in", busy || name.isBlank() || password.length < if (setup) 8 else 1, ::submit)
                    if (setup && password.length in 1..7) Text("The password needs at least 8 characters.", color = c.quiet, fontSize = 14.sp)
                    if (cloud) Row {
                        Link("Forgot password") {
                            goal = CodeKind.reset
                            go(Step.Email)
                        }
                        Link("Back") { go(Step.Welcome) }
                    } else Link("Use another server") { go(Step.Server) }
                }
                step == Step.Email -> {
                    Text(
                        if (goal == CodeKind.signup) "We'll send you a code to check that the address is yours."
                        else "We'll send you a code to set a new one. Your notes can only be opened with a device where you used Noteheim before, because we don't have the key.",
                        color = c.quiet,
                    )
                    Email()
                    Primary("Send code", busy || '@' !in name, ::email)
                    if (goal == CodeKind.signup) {
                        val style = TextLinkStyles(SpanStyle(c.link, textDecoration = TextDecoration.Underline))
                        Text(
                            buildAnnotatedString {
                                append("By creating an account you confirm that you're at least 16 and agree to the ")
                                withLink(LinkAnnotation.Url("$LEGAL/terms", style)) { append("terms") }
                                append(". The ")
                                withLink(LinkAnnotation.Url("$LEGAL/privacy", style)) { append("privacy policy") }
                                append(" says what we do with your data.")
                            },
                            color = c.quiet, fontSize = 14.sp,
                        )
                    }
                    Link("Back") { go(if (goal == CodeKind.signup) Step.Welcome else Step.Account) }
                }
                step == Step.Code -> {
                    Text("We sent a code with 6 digits to ${name.trim()}. It works for 15 minutes.", color = c.quiet)
                    Field("Code", code, KeyboardType.Number, ImeAction.Go, focus = true, go = ::code) { code = it }
                    Primary("Continue", busy || code.count(Char::isDigit) != 6, ::code)
                    Row {
                        Link("Send a new code") {
                            run {
                                send()
                                code = ""
                                say(context, "We sent a new code")
                            }
                        }
                        Link("Back") { go(Step.Email) }
                    }
                }
                else -> {
                    var shown by remember { mutableStateOf(false) }
                    Text("It locks your notes, and we never see it. If you forget it, only a device that you have used before can open them.", color = c.quiet)
                    Field("Password, at least 8 characters", password, KeyboardType.Password, ImeAction.Go, type = ContentType.NewPassword, shown = shown, focus = true, go = { if (password.length >= 8) choose() }) { password = it }
                    ShowPassword(shown) { shown = it }
                    Primary(if (goal == CodeKind.signup) "Create account" else "Set password", busy || password.length < 8, ::choose)
                    Link("Back") { go(Step.Email) }
                }
            }
            } }
            checking?.let { Human(it::complete) }
            if (error.isNotEmpty()) Text(error, arriving().semantics { liveRegion = LiveRegionMode.Polite }, c.danger)
            if (locked) TextButton(::startEmpty, enabled = !busy) { Text("Start again without my notes", color = c.danger) }
        }
    }
}

/** On Google Play they are copies without the menu of the website, which has the plans in it. */
val LEGAL = if (PLAY) "$SITE/app" else SITE

/**
 * Turnstile, which keeps robots away from sign-ups and passwords. It is a page of the website, and all it can do here is to hand
 * over its token. An empty one means that it couldn't be loaded.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun Human(passed: (String) -> Unit) = AndroidView(
    {
        WebView(it).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(Robots(passed), "Android")
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) passed("")
                }
            }
            loadUrl("$SITE/human")
        }
    },
    Modifier.size(300.dp, 70.dp),
    onRelease = WebView::destroy,
)

private class Robots(private val passed: (String) -> Unit) {
    @JavascriptInterface
    fun human(token: String) = passed(token)
}

@Composable
fun Logo(size: Dp) = Box(Modifier.size(size).clip(RoundedCornerShape(size * .23f)).background(Marigold)) {
    // The drawing has the wide margins of a launcher icon.
    Image(painterResource(R.drawable.note), null, Modifier.fillMaxSize().scale(1.5f))
}

@Composable
fun Primary(label: String, disabled: Boolean = false, click: () -> Unit) = Button(
    click,
    enabled = !disabled,
    shape = RoundedCornerShape(12.dp),
    colors = ButtonDefaults.buttonColors(Marigold, OnMarigold),
) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }

@Composable
fun Field(
    label: String, value: String, keyboard: KeyboardType, action: ImeAction,
    hint: String? = null, type: ContentType? = null, shown: Boolean = false, focus: Boolean = false, go: () -> Unit = {}, change: (String) -> Unit,
) {
    val first = remember { FocusRequester() }
    if (focus) LaunchedEffect(Unit) { first.requestFocus() }
    OutlinedTextField(
        value,
        change,
        Modifier.fillMaxWidth().focusRequester(first).semantics { if (type != null) contentType = type },
        label = { Text(label) },
        placeholder = hint?.let { { Text(it) } },
        singleLine = true,
        visualTransformation = if (keyboard == KeyboardType.Password && !shown) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = keyboard, imeAction = action),
        keyboardActions = KeyboardActions(onGo = { go() }),
    )
}
