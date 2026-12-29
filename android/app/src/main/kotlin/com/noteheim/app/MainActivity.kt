package com.noteheim.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.noteheim.app.ui.LocalToday
import com.noteheim.app.ui.Main
import com.noteheim.app.ui.PairLink
import com.noteheim.app.ui.SignIn
import com.noteheim.app.ui.Theme
import com.noteheim.app.ui.Ui
import com.noteheim.app.ui.swap
import com.noteheim.app.ui.today
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val ui: Ui by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Repo.ready()
        // When signing in was not finished. Unsent messages stay.
        if (Repo.me.value != null && !Repo.signedIn && !Repo.local) ui.expired = true
        ui.restore(getPreferences(MODE_PRIVATE))
        if (savedInstanceState == null) take(intent)
        lifecycleScope.launch { Repo.signedOut.collect { ui.expired = true } }
        setContent {
            Theme {
                val me by Repo.me.collectAsState()
                val signIn = me == null || ui.expired || ui.link != null || ui.connecting
                AnimatedContent(signIn to ui.link, transitionSpec = { swap() }, contentKey = { it.first }, label = "app") { (signIn, link) -> if (signIn) {
                    SignIn(link, {
                        ui.link = null
                        ui.connecting = false
                    }) {
                        ui.expired = false
                        ui.connecting = false
                        ui.link = null
                    }
                } else {
                    CompositionLocalProvider(LocalToday provides today()) { Main(ui) }
                } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Repo.start()
    }

    override fun onStop() {
        super.onStop()
        ui.save(getPreferences(MODE_PRIVATE))
        Repo.stop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    /** Something shared from another app, or a pairing link from the camera. */
    private fun take(intent: Intent) {
        // Reopening from the list of recent apps delivers the old intent again.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            REMINDER -> ui.reveal = intent.getStringExtra("id").orEmpty()
            Intent.ACTION_VIEW -> {
                val u = intent.data ?: return
                ui.link = PairLink(u.getQueryParameter("server") ?: return, u.getQueryParameter("code") ?: return)
            }
            Intent.ACTION_SEND -> share(intent, listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)))
            Intent.ACTION_SEND_MULTIPLE ->
                share(intent, IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty())
        }
    }

    private fun share(intent: Intent, files: List<Uri>) {
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        if (!text.isNullOrBlank()) ui.append(text.toString())
        // Another app must not be able to make us read, and upload, our own private files.
        // The host and not the authority, which may have a user's number in front: 0@io.github...
        val foreign = files.filter { it.scheme == "content" && it.host != "$packageName.files" }
        ui.add(applicationContext, foreign)
    }
}
