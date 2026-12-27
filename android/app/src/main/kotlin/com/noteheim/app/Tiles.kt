package com.noteheim.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws a map from the shapes that OpenFreeMap gives out, in our own colors. It's a picture that stays still,
 * so it needs no map library. The same as in web/src/lib/map.ts.
 */
object Tiles {
    /** Another provider with the same layers (OpenMapTiles) only needs another address here. The credit under the map belongs to it. */
    private const val SERVER = "https://tiles.openfreemap.org/planet/latest"

    /** A tile covers this many dp. That's twice as much as usual, and it still has every street in a third of the download. */
    const val SIZE = 1024

    /** Lines are points after each other: x, y, x, y… A ring ends where it has started. */
    class Shape(val tags: Map<String, String>, val type: Int, val lines: List<FloatArray>) {
        operator fun get(tag: String) = tags[tag].orEmpty()
    }

    /** Where a tile starts from the top left corner of the picture. */
    class Placed(val layers: Map<String, List<Shape>>, val left: Float, val top: Float)

    private var http: OkHttpClient? = null

    /** An older map is better than none when there is no internet. */
    @Synchronized
    private fun http(context: Context) = http ?: OkHttpClient.Builder().cache(Cache(File(context.cacheDir, "map"), 20_000_000)).callTimeout(20, TimeUnit.SECONDS).build().also { http = it }
    private val cached = CacheControl.Builder().maxStale(30, TimeUnit.DAYS).build()

    fun load(context: Context, z: Int, x: Int, y: Int): Map<String, List<Shape>>? = try {
        val request = Request.Builder().url("$SERVER/$z/$x/$y.pbf").cacheControl(cached).header("User-Agent", "Noteheim/${BuildConfig.VERSION_NAME} (+https://github.com/noteheim/noteheim)").build()
        http(context).newCall(request).execute().use { if (it.isSuccessful) read(it.body.bytes()) else null }
    } catch (_: IOException) {
        null
    }

    private val wanted = setOf("landcover", "landuse", "water", "waterway", "building", "transportation", "transportation_name", "place")

    /** The fields of a Protocol Buffers message. */
    private class Fields(val b: ByteArray, var i: Int = 0, val end: Int = b.size) {
        var field = 0
        var number = 0L

        fun varint(): Long {
            var n = 0L
            var shift = 0
            while (true) {
                if (i >= end || shift > 63) throw IOException("The tile is cut off")
                val byte = b[i++].toInt()
                n = n or ((byte and 127).toLong() shl shift)
                if (byte >= 0) return n
                shift += 7
            }
        }

        fun next(): Boolean {
            if (i >= end) return false
            val key = varint()
            field = (key shr 3).toInt()
            number = when ((key and 7).toInt()) {
                0 -> varint().also { length = 0 }
                2 -> varint().also { skip(it) }
                5 -> 4L.also { skip(it) }
                else -> 8L.also { skip(it) }
            }
            return true
        }

        private var length = 0
        private fun skip(n: Long) {
            if (n < 0 || n > end - i) throw IOException("The tile is cut off")
            length = n.toInt()
            i += length
        }

        fun inside() = Fields(b, i - length, i)
        fun text() = String(b, i - length, length)
        fun numbers() = inside().run { buildList { while (i < end) add(varint().toInt()) } }
    }

    /** https://github.com/mapbox/vector-tile-spec/tree/master/2.1 */
    fun read(tile: ByteArray): Map<String, List<Shape>> {
        val layers = mutableMapOf<String, List<Shape>>()
        val all = Fields(tile)
        while (all.next()) {
            if (all.field != 3) continue
            var name = ""
            var extent = 4096L
            val keys = mutableListOf<String>()
            val values = mutableListOf<String>()
            val features = mutableListOf<Fields>()
            val layer = all.inside()
            while (layer.next()) when (layer.field) {
                1 -> name = layer.text()
                2 -> features += layer.inside()
                3 -> keys += layer.text()
                4 -> values += layer.inside().run { if (next() && field == 1) text() else "" } // only text matters here
                5 -> extent = maxOf(1, layer.number)
            }
            if (name !in wanted) continue
            layers[name] = features.map { f ->
                val tags = mutableMapOf<String, String>()
                var type = 0
                var lines = emptyList<FloatArray>()
                while (f.next()) when (f.field) {
                    2 -> f.numbers().chunked(2).forEach { pair -> keys.getOrNull(pair[0])?.let { tags[it] = values.getOrNull(pair.last()).orEmpty() } }
                    3 -> type = f.number.toInt()
                    4 -> lines = lines(f.numbers(), SIZE / extent.toFloat())
                }
                Shape(tags, type, lines)
            }
        }
        return layers
    }

    private fun lines(commands: List<Int>, scale: Float): List<FloatArray> {
        val all = mutableListOf<MutableList<Float>>()
        var x = 0
        var y = 0
        fun signed(n: Int) = (n ushr 1) xor -(n and 1)
        var i = 0
        while (i < commands.size) {
            val command = commands[i] and 7
            var count = commands[i++] ushr 3
            if (command == 7) {
                all.lastOrNull()?.let { it += listOf(it[0], it[1]) }
                continue
            }
            while (count-- > 0 && i + 1 < commands.size) {
                x += signed(commands[i++])
                y += signed(commands[i++])
                if (command == 1 || all.isEmpty()) all += mutableListOf<Float>()
                all.last() += listOf(x * scale, y * scale)
            }
        }
        return all.map { it.toFloatArray() }
    }

    private class Colors(val land: Int, val green: Int, val water: Int, val house: Int, val edge: Int, val road: Int, val main: Int, val mainEdge: Int, val rail: Int, val text: Int, val strong: Int)

    private fun colors(vararg c: String) = c.map { Color.parseColor("#$it") }.let { Colors(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7], it[8], it[9], it[10]) }
    private val light by lazy { colors("efebe2", "d3e5bf", "a9d0e2", "e5dfd3", "d8d0c0", "ffffff", "fbe5a6", "dcc27f", "b3aca0", "5b5648", "3a3730") }
    private val dark by lazy { colors("23292c", "263a2d", "1b4257", "2d3437", "1b2023", "444d51", "6f5b2b", "1b2023", "59615f", "a9b0ae", "dfe3e1") }

    /** How wide a road is where one street can be told from another, in order. */
    private val roads = listOf("path" to 1f, "track" to 1.5f, "service" to 2.5f, "minor" to 5f, "tertiary" to 6.5f, "secondary" to 8f, "primary" to 9f, "trunk" to 9f, "motorway" to 10f)
    private val places = listOf("country", "state", "city", "town", "village", "suburb", "quarter", "neighbourhood", "hamlet")
    private val greens = setOf("grass", "wood", "cemetery", "pitch", "playground", "park", "garden")

    /** [detail]: 1 where a street can be told from another, less for a larger area. The size is in dp, and [density] is for the picture. */
    fun draw(tiles: List<Placed>, width: Float, height: Float, density: Float, detail: Float, night: Boolean): Bitmap {
        val picture = Bitmap.createBitmap((width * density).toInt(), (height * density).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture).apply { scale(density, density) }
        val c = if (night) dark else light
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }

        fun path(layer: String, filter: (Shape) -> Boolean) = Path().apply {
            for (t in tiles) for (s in t.layers[layer].orEmpty()) if (filter(s)) for (l in s.lines) for (i in 0..<l.size / 2) {
                if (i == 0) moveTo(l[0] + t.left, l[1] + t.top) else lineTo(l[2 * i] + t.left, l[2 * i + 1] + t.top)
            }
        }
        fun fill(color: Int, p: Path) = canvas.drawPath(p, paint.apply { this.color = color; style = Paint.Style.FILL })
        fun line(color: Int, w: Float, p: Path) = canvas.drawPath(p, paint.apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = w })
        fun Shape.above() = this["brunnel"] != "tunnel"

        canvas.drawColor(c.land)
        fill(c.green, path("landcover") { it["class"] in greens })
        fill(c.green, path("landuse") { it["class"] in greens })
        fill(c.water, path("water") { it.above() })
        line(c.water, 2f, path("waterway") { it.above() })
        fill(c.house, path("building") { true })

        val streets = roads.map { (name, _) -> path("transportation") { it.type == 2 && it["class"] == name && it.above() } }
        fun wide(i: Int) = maxOf(1f, roads[i].second * detail)
        fill(c.road, path("transportation") { it.type == 3 && it["class"] != "pier" })
        streets.forEachIndexed { i, p -> if (i > 1) line(if (i > 4) c.mainEdge else c.edge, wide(i) + 1.5f, p) }
        line(c.rail, 1.5f, path("transportation") { it.type == 2 && it["class"] == "rail" && it.above() })
        streets.forEachIndexed { i, p -> line(if (i > 4) c.main else c.road, wide(i), p) }

        // Names, the important ones first. One that would touch another is left out, and so is one under the pin.
        val taken = mutableListOf(RectF(width / 2 - 20, height / 2 - 44, width / 2 + 20, height / 2 + 6), RectF(width - 190, height - 18, width, height))
        paint.textAlign = Paint.Align.CENTER
        fun font(size: Float, weight: Int) = paint.apply { textSize = size; typeface = Typeface.create(Typeface.DEFAULT, weight, false) }
        fun write(name: String, x: Float, y: Float, angle: Double, size: Float, weight: Int, color: Int): Boolean {
            val w = font(size, weight).measureText(name) / 2 + 3
            val (across, down) = abs(cos(angle)).toFloat() to abs(sin(angle)).toFloat()
            val (dx, dy) = across * w + down * size * .6f to down * w + across * size * .6f
            val box = RectF(x - dx, y - dy, x + dx, y + dy)
            if (box.left < 0 || box.top < 0 || box.right > width || box.bottom > height || taken.any { RectF.intersects(it, box) }) return false
            taken += box
            canvas.save()
            canvas.rotate((angle * 180 / PI).toFloat(), x, y)
            val base = y - (paint.ascent() + paint.descent()) / 2
            canvas.drawText(name, x, base, paint.apply { this.color = c.land; style = Paint.Style.STROKE; strokeWidth = 3f })
            canvas.drawText(name, x, base, paint.apply { this.color = color; style = Paint.Style.FILL })
            canvas.restore()
            return true
        }

        tiles.flatMap { t -> t.layers["place"].orEmpty().mapNotNull { s -> s.lines.firstOrNull()?.let { Triple(s, it[0] + t.left, it[1] + t.top) } } }
            .map { places.indexOf(it.first["class"]) to it }.filter { (i, it) -> i >= 0 && it.first["name"].isNotEmpty() }.sortedBy { it.first }
            .forEach { (i, it) -> write(it.first["name"], it.second, it.third, 0.0, if (i < 4) 15f else if (i < 6) 13f else 12f, 600, c.strong) }

        class Run(val name: String, val kind: Int, val length: Float, val x: Float, val y: Float, val angle: Double)
        val runs = mutableListOf<Run>()
        for (t in tiles) for (s in t.layers["transportation_name"].orEmpty()) if (s["name"].isNotEmpty()) for (l in s.lines) for (i in 0..<l.size / 2 - 1) {
            fun angle(from: Int, to: Int) = atan2((l[2 * to + 1] - l[2 * from + 1]).toDouble(), (l[2 * to] - l[2 * from]).toDouble())
            // As far as the street goes straight
            val first = angle(i, i + 1)
            var j = i + 1
            while (j + 1 < l.size / 2 && abs(sin(angle(j, j + 1) - first)) < .25) j++
            val (x, y) = (l[2 * i] + l[2 * j]) / 2 + t.left to (l[2 * i + 1] + l[2 * j + 1]) / 2 + t.top
            runs += Run(s["name"], roads.indexOfFirst { it.first == s["class"] }, hypot(l[2 * j] - l[2 * i], l[2 * j + 1] - l[2 * i + 1]), x, y, angle(i, j))
        }
        val done = mutableSetOf<String>()
        for (r in runs.sortedWith(compareByDescending<Run> { it.kind }.thenByDescending { it.length })) {
            if (r.name in done || font(10.5f, 500).measureText(r.name) >= r.length) continue
            // Never upside down
            if (write(r.name, r.x, r.y, if (abs(r.angle) > PI / 2) r.angle + PI else r.angle, 10.5f, 500, c.text)) done += r.name
        }
        return picture
    }
}
