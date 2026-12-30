package com.noteheim.app.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.noteheim.app.Live
import com.noteheim.app.PLACE
import com.noteheim.app.Place
import com.noteheim.app.Repo
import com.noteheim.app.allowed
import com.noteheim.app.formatPlace
import com.noteheim.app.locate
import com.noteheim.app.metres
import kotlinx.coroutines.delay

/** Where this phone is, and whether to send it once or for a while. */
@Composable
fun Locate(plans: () -> Unit, sent: () -> Unit, close: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    var place by remember { mutableStateOf<Place?>(null) }
    /** Where the pin was put instead. */
    var chosen by remember { mutableStateOf<Place?>(null) }
    var zoom by remember { mutableStateOf<Int?>(null) }
    var may by remember { mutableStateOf(allowed(context)) }
    var on by remember { mutableStateOf(true) }
    var answered by rememberSaveable { mutableStateOf(false) }
    var late by remember { mutableStateOf(false) }
    var minutes by rememberSaveable { mutableIntStateOf(0) }

    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        may = allowed(context)
        answered = true
    }
    LaunchedEffect(Unit) { if (!may && !answered) ask.launch(PLACE) }
    // Also after coming back from the settings.
    LifecycleResumeEffect(Unit) {
        may = allowed(context)
        on = LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java))
        onPauseOrDispose { }
    }
    // Followed while the question is open, because the first position is often the worst.
    LaunchedEffect(may, on) { if (may && on) locate(context, 1000).collect { place = it } }
    LaunchedEffect(may, on) {
        late = false
        delay(30_000)
        late = may && on
    }

    fun begin() {
        Live.start(context, place ?: return, minutes * 60_000L)
        sent()
        close()
    }
    fun move(right: Float, down: Float, closer: Int) {
        val from = chosen ?: place ?: return
        val z = zoom ?: zoom(from)
        // Only a look from closer or further is not a move.
        if (right != 0f || down != 0f) chosen = shift(from, right, down, z)
        zoom = (z + closer).coerceIn(0, CLOSEST)
    }
    // Without the permission it still works, only the notification with the button to stop it is missing.
    val notify = rememberLauncherForActivityResult(RequestPermission()) { begin() }
    fun live(m: Int) {
        if (m > 60 && Repo.me.value?.plan == "free") return plans()
        minutes = m
        if (Build.VERSION.SDK_INT >= 33) notify.launch(POST_NOTIFICATIONS) else begin()
    }

    // The usual width leaves too little for the map and the buttons on a phone.
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(horizontal = 16.dp).widthIn(max = 440.dp).fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = c.bar) {
            Column(Modifier.verticalScroll(rememberScrollState()).smooth().padding(top = 20.dp, bottom = 8.dp), Arrangement.spacedBy(12.dp)) {
                val inside = Modifier.padding(horizontal = 20.dp)
                Text("Location", inside.semantics { heading() }, c.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                val p = place
                val problem = when {
                    p != null -> null
                    !may -> if (answered) "Noteheim isn't allowed to see your location. You can change that in the phone's settings." else ""
                    !on -> "Location is turned off on this phone."
                    late -> "Your location can't be found. It works better near a window or outside."
                    else -> null
                }
                if (p != null) (chosen ?: p).let { pin ->
                    PlaceMap(pin, arriving(), zoom ?: zoom(pin), ::move)
                }
                else Box(Modifier.fillMaxWidth().height(240.dp).background(c.field).padding(horizontal = 20.dp), Alignment.Center) {
                    if (problem == null) Late(300) { Quiet("Finding your location…") }
                    else Text(problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, c.quiet, fontSize = 15.sp, textAlign = TextAlign.Center)
                }
                // Always as high, otherwise the map would move away from the finger.
                if (p != null) FlowRow(inside.fillMaxWidth().heightIn(min = 48.dp), Arrangement.SpaceBetween, Arrangement.Center, Alignment.CenterVertically) {
                    if (chosen != null) {
                        Quiet("You moved the pin", Modifier.padding(end = 12.dp))
                        TextButton({ chosen = null; zoom = null }, contentPadding = PaddingValues(0.dp)) { Text("Put it back", color = c.link, fontSize = 15.sp) }
                    } else {
                        if (p.acc != null) Quiet("Accurate to about ${metres(p.acc)}", Modifier.padding(end = 12.dp))
                        Quiet("Drag to adjust")
                    }
                }
                Column(inside, Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), propagateMinConstraints = true) {
                        if (!may && answered && p == null) Primary("Open settings") {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        } else if (!on && p == null) Primary("Turn on location") {
                            runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                        } else Primary("Send this location", p == null) {
                            Repo.send(formatPlace(chosen ?: p!!))
                            sent()
                            close()
                        }
                    }
                    Text("Share live location for", Modifier.padding(top = 4.dp).semantics { heading() }, c.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Even {
                        for ((m, label) in listOf(15 to "15 min", 60 to "1 hour", 480 to "8 hours")) Secondary(label, p == null, Modifier.heightIn(min = 44.dp), 8.dp) { live(m) }
                    }
                    Text(
                        (if (Repo.local) "It is updated as you move" else "Your other devices see where you are, and so does anyone you give a public link to") + ". It goes on with the screen off. It shares where you really are, not the pin.",
                        color = c.quiet, fontSize = 13.sp, lineHeight = 18.sp,
                    )
                }
                TextButton(close, Modifier.align(Alignment.End).padding(horizontal = 8.dp)) { Text("Cancel", color = c.link, fontSize = 15.sp) }
            }
        }
    }
}
