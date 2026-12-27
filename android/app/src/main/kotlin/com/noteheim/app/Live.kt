package com.noteheim.app

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.text.format.DateFormat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.noteheim.app.ui.say
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/* The numbers are explained in web/src/lib/live.svelte.ts. */
const val LOOK = 30_000L
private const val LOOKED = 70_000L
private const val MOVING = 10_000L
private const val STILL = 30_000L
private const val SOONEST = 5000L

/**
 * Live locations, with the same rules as in the web app: this phone keeps the positions to itself and only sends them
 * while somebody looks, on another device or on the page of a public link. State changes on the main thread only.
 */
object Live {
    /** What this phone shares. */
    @Serializable
    data class Here(
        val id: String,
        val place: Place,
        /** The last one that was sent to somebody. */
        val sent: Place? = null,
    )

    val here = MutableStateFlow<Here?>(null)

    /** From other devices, by note. */
    val newest = MutableStateFlow<Map<String, Place>>(emptyMap())

    /** Somebody else looks at where this phone is. */
    val watched = MutableStateFlow(false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefs: SharedPreferences
    private var last: Place? = null
    private var lookedAt = 0L
    private var sentAt = 0L
    private var keptAt = 0L

    /** Somebody has just started to look and has no position yet. */
    private var asked = false

    fun load(context: Context) {
        prefs = context.getSharedPreferences("live", Context.MODE_PRIVATE)
        here.value = prefs.getString("here", null)?.let { json.decodeFromString<Here>(it) }
    }

    private fun keep(h: Here?) {
        here.value = h
        prefs.edit().putString("here", h?.let { json.encodeToString(it) }).apply()
    }

    /** Where a note says to be, with the newest position that this phone knows. */
    fun current(m: Message, here: Here? = this.here.value, newest: Map<String, Place> = this.newest.value): Place? {
        val note = parsePlace(m.body)
        if (note?.live == null) return note
        val known = listOfNotNull(note, newest[m.id], here?.takeIf { it.id == m.id }?.place)
        return known.maxBy { it.at }.copy(live = known.minOf { it.live!! })
    }

    private fun notes(id: String) = Notes(shareKey(Repo.api.session.key, id))
    private fun send(id: String, p: Place) {
        if (Repo.signedIn) Repo.signal("live", id, "data" to notes(id).sealPosition(p))
    }

    fun start(context: Context, p: Place, ms: Long) {
        here.value?.let { stop(it.id) } // one at a time
        val now = System.currentTimeMillis()
        val place = p.copy(live = now + ms, at = now)
        keep(Here(Repo.send(formatPlace(place)), place))
        resume(context)
    }

    /** Also after Android has ended the app. Without the permission to look for places in the background it can only go on when the app is opened. */
    fun resume(context: Context) {
        val h = here.value ?: return
        if (!isLive(h.place)) return expire()
        if (!allowed(context)) return stop(h.id)
        ContextCompat.startForegroundService(context, Intent(context, LiveService::class.java))
    }

    /** On this phone or on another device, which notices it. */
    fun stop(id: String) {
        val now = System.currentTimeMillis()
        val mine = here.value?.takeIf { it.id == id }
        // Positions that nobody has seen stay here.
        val place = if (mine != null) mine.sent else newest.value[id]
        scope.launch {
            val end = place ?: Repo.find(id)?.let { parsePlace(it.body) }
            if (end != null) {
                Repo.amend(id, formatPlace(end.copy(live = now)))
                send(id, end.copy(live = now, at = now))
            }
            if (mine != null && here.value?.id == id) end()
        }
    }

    /** Its time is over. The others know it by themselves, they only may not have the last place. */
    private fun expire() {
        val h = here.value ?: return
        if (h.sent != null) Repo.amend(h.id, formatPlace(h.sent.copy(live = h.place.live)))
        end()
    }

    private fun end() {
        keep(null)
        last = null
        lookedAt = 0
        sentAt = 0
        keptAt = 0
        asked = false
        watched.value = false
    }

    /** Somebody else uses this phone from now on. */
    fun forget() {
        end()
        newest.value = emptyMap()
    }

    fun found(p: Place) {
        last = p
        tick()
    }

    /** It may have been stopped or deleted on another device. */
    suspend fun check() {
        val h = here.value ?: return
        if (Repo.outbox.value.none { it.id == h.id }) {
            val live = Repo.find(h.id)?.let { parsePlace(it.body)?.live }
            if (here.value?.id == h.id && live != h.place.live) return end()
        }
        tick()
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val h = here.value ?: return
        val looked = now - lookedAt < LOOKED
        watched.value = looked
        if (!isLive(h.place, now)) return expire()
        val last = last ?: return
        // Found again and again, so the phone is still there. Without a signal it may be anywhere else by now.
        val place = last.copy(live = h.place.live, at = if (now - last.at < STILL + 2 * SOONEST) now else last.at)
        if (looked && asked) {
            if (now - sentAt < SOONEST) return // the next check is soon
        } else {
            // Timers are never exact.
            if (now - keptAt + 500 < if (moved(h.place, place)) MOVING else STILL) return
            if (place.at <= h.place.at) return // nothing new since the signal was lost
        }
        keptAt = now
        keep(h.copy(place = place, sent = if (looked) place else h.sent))
        if (!looked) return
        asked = false
        sentAt = now
        send(h.id, place)
    }

    fun heard(b: Batch) {
        if (b.watch != null && b.watch.id == here.value?.id) {
            lookedAt = System.currentTimeMillis()
            asked = asked || b.watch.first
            tick()
        }
        val live = b.live ?: return
        if (!Repo.signedIn) return
        val p = notes(live.id).openPosition(live.data, newest.value[live.id]) ?: return
        if (live.id != here.value?.id) newest.update { it + (live.id to p) }
        else if (!isLive(p)) end() // stopped on another device, which also writes it down
    }

    /** Somebody looks at the location of another device here. */
    fun look(id: String) = Repo.signal("watch", id, "first" to ((newest.value[id]?.at ?: 0) <= System.currentTimeMillis() - STILL - SOONEST))
}

/* ---------- Where this phone is ---------- */

val PLACE = arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
fun allowed(context: Context) = PLACE.any { context.checkSelfPermission(it) == PERMISSION_GRANTED }

private fun Location.place() = Place(latitude, longitude, accuracy.toDouble().takeIf { hasAccuracy() }, at = System.currentTimeMillis())

/** From the system itself, so it also works on phones without Google. Needs the permission. */
@SuppressLint("MissingPermission")
fun locate(context: Context, every: Long): Flow<Place> = callbackFlow {
    val manager = context.getSystemService(LocationManager::class.java)
    var best: Location? = null
    // Not a lambda: Android 10 also calls the other methods, which have no body there.
    val listener = object : LocationListenerCompat {
        override fun onLocationChanged(location: Location) {
            // The network answers first and the satellites are better.
            val b = best
            val old = b == null || location.elapsedRealtimeNanos - b.elapsedRealtimeNanos > 2_500_000 * every
            if (!old && location.provider != b.provider && location.accuracy > b.accuracy) return
            best = location
            trySend(location.place())
        }
    }
    val fine = context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED
    val providers = if (Build.VERSION.SDK_INT >= 31 && manager.hasProvider(LocationManager.FUSED_PROVIDER)) listOf(LocationManager.FUSED_PROVIDER)
    else listOfNotNull(LocationManager.GPS_PROVIDER.takeIf { fine }, LocationManager.NETWORK_PROVIDER).filter { it in manager.allProviders }
    val request = LocationRequestCompat.Builder(every).setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY).build()
    for (p in providers) LocationManagerCompat.requestLocationUpdates(manager, p, request, listener, Looper.getMainLooper())
    awaitClose { manager.removeUpdates(listener) }
}

private const val STOP = "stop"

/** Keeps this phone's live location going with the screen off. The notification doesn't say where the phone is. */
class LiveService : Service() {
    private val scope = MainScope()
    private var running = false
    private lateinit var awake: PowerManager.WakeLock

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "noteheim:live").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Repo.ready()
        val h = Live.here.value
        if (intent?.action == STOP) h?.let { Live.stop(it.id) }
        try {
            // Android wants to see it after every start, even if there is nothing left to do.
            ServiceCompat.startForeground(this, 1, notification(h?.place?.live), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: RuntimeException) { // the permission was taken away, or the app isn't on the screen anymore
            say(this, "Your live location stopped")
            h?.let { Live.stop(it.id) }
        }
        if (h == null) stopSelf() else {
            // ponytail: awake for all of it. Asleep, the phone could miss that somebody looks. The satellites need far more power.
            awake.acquire(maxOf(0, h.place.live!! - System.currentTimeMillis()) + 60_000)
            if (!running) follow()
        }
        return START_NOT_STICKY
    }

    private fun follow() {
        running = true
        scope.launch {
            // Often while somebody looks, here or somewhere else.
            combine(Live.watched, Repo.front) { a, b -> a || b }.distinctUntilChanged()
                .collectLatest { often -> locate(this@LiveService, if (often) 10_000 else 30_000).collect(Live::found) }
        }
        scope.launch {
            while (true) {
                delay(5000)
                Live.check()
            }
        }
        scope.launch {
            Live.here.first { it == null }
            stopSelf()
        }
    }

    private fun notification(until: Long?) = NotificationCompat.Builder(this, "live")
        .also { getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("live", "Live location", NotificationManager.IMPORTANCE_LOW)) }
        .setSmallIcon(R.drawable.pin)
        .setContentTitle("Sharing your live location")
        .setContentText(until?.let { "Until ${DateFormat.getTimeFormat(this).format(it)}" })
        .setOngoing(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).setAction(REMINDER).putExtra("id", Live.here.value?.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .addAction(0, "Stop", PendingIntent.getService(this, 0, Intent(this, LiveService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE))
        .build()

    override fun onDestroy() {
        scope.cancel()
        awake.release()
        Repo.rest()
    }
}
