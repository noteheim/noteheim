package com.noteheim.app

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/* Places. The same as web/src/lib/geo.ts, which explains how a note says one. */

@Serializable
data class Place(
    val lat: Double,
    val lon: Double,
    /** How far off it can be, in metres. */
    val acc: Double? = null,
    /** Until when it is shared live, in ms. */
    val live: Long? = null,
    val at: Long = 0,
)

// Not \d, which on Android also means the digits of other scripts.
private val GEO = Regex("""geo:(-?[0-9]{1,2}(?:\.[0-9]{1,10})?),(-?[0-9]{1,3}(?:\.[0-9]{1,10})?)(?:;u=([0-9]{1,8}))?(?:;live=([0-9]{13});at=([0-9]{13}))?""")

fun parsePlace(body: String): Place? {
    if (!body.startsWith("geo:")) return null
    val (lat, lon, acc, live, at) = GEO.matchEntire(body)?.destructured ?: return null
    if (abs(lat.toDouble()) > 90 || abs(lon.toDouble()) > 180) return null
    return Place(lat.toDouble(), lon.toDouble(), acc.toDoubleOrNull(), live.toLongOrNull(), at.toLongOrNull() ?: 0)
}

private fun digits(x: Double) = "%.5f".format(Locale.ROOT, x)

fun formatPlace(p: Place): String {
    val acc = p.acc?.let { ";u=${min(ceil(it), 99_999_999.0).toLong()}" }.orEmpty()
    return "geo:${digits(p.lat)},${digits(p.lon)}$acc${p.live?.let { ";live=$it;at=${p.at}" }.orEmpty()}"
}

fun coordinates(p: Place) = "${digits(p.lat)}, ${digits(p.lon)}"
fun mapsLink(p: Place) = "https://www.google.com/maps/search/?api=1&query=${digits(p.lat)},${digits(p.lon)}"

/** For the maps app on this phone, whichever it is. */
fun geoLink(p: Place) = "${digits(p.lat)},${digits(p.lon)}".let { "geo:$it?q=$it" }

/** What a note says where there is no map, no checkbox and no poll: in the search, in reminders and when several are copied. */
fun readable(body: String): String =
    parsePlace(body)?.let { "${if (it.live != null) "Live location" else "Location"} ${coordinates(it)}" } ?: parsePoll(body)?.let { body.substringBeforeLast('\n') }
        ?: parseSnippet(body)?.let { "${it.title}\n${unmarked(it.text)}".trim() } ?: parseList(body)?.let(::plain) ?: body

/** In metres. Good enough for the distances somebody moves in half a minute. */
fun distance(a: Place, b: Place): Double {
    val rad = PI / 180
    val x = ((b.lon - a.lon + 540) % 360 - 180) * rad * cos((a.lat + b.lat) / 2 * rad)
    return hypot(x, (b.lat - a.lat) * rad) * 6_371_000
}

/** Further than the position can be off, so standing still isn't a move. */
fun moved(a: Place, b: Place) = distance(a, b) > maxOf(10.0, a.acc ?: 0.0, b.acc ?: 0.0)

fun metres(m: Double) = if (m < 1000) "${ceil(m).toInt()} m" else "${(if (m < 10_000) "%.1f" else "%.0f").format(Locale.ROOT, m / 1000)} km"

fun isLive(p: Place?, now: Long = System.currentTimeMillis()) = p?.live != null && p.live > now

/** What the note says after a change. A quiet one only fills an empty note or moves a live location. Everything that somebody has written is merged, with checklists by item. */
fun written(body: String, o: Op) = when {
    o.kind != Kind.Edit -> body
    o.base != null -> if (o.quiet || parseSnippet(body) != null) mergeNotes(o.base, o.body, body) else mergeText(o.base, o.body, body)
    o.quiet && body.isNotEmpty() && parsePlace(body)?.live == null -> body
    else -> o.body
}
