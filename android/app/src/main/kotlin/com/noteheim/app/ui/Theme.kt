package com.noteheim.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The same palette as web/src/app.css. */
class Palette(
    val canvas: Color, val staff: Color, val bar: Color, val field: Color, val note: Color, val noteCode: Color,
    val ink: Color, val quiet: Color, val quietOnNote: Color, val link: Color, val danger: Color,
)

val Marigold = Color(0xFFF6B21B)
val OnMarigold = Color(0xFF1C2326)
val Scrim = Color(0x9E1C2326)

private val light = Palette(
    Color(0xFFDFE5E7), Color(0xFFCDD6D9), Color(0xFFF7F9F9), Color(0xFFE9EEEF), Color(0xFFFFF3C9), Color(0xFFF3DFA0),
    Color(0xFF1C2326), Color(0xFF5C686C), Color(0xFF7A6420), Color(0xFF7D5000), Color(0xFFB3261E),
)
private val dark = Palette(
    Color(0xFF13181A), Color(0xFF1D2427), Color(0xFF1E2427), Color(0xFF2A3236), Color(0xFF2F3538), Color(0xFF22282B),
    Color(0xFFE8EDEE), Color(0xFF98A5AA), Color(0xFFA2ADB1), Color(0xFFFFC74D), Color(0xFFFF8A80),
)

val LocalPalette = staticCompositionLocalOf { light }

@Composable
fun Theme(content: @Composable () -> Unit) {
    val night = isSystemInDarkTheme()
    val c = if (night) dark else light
    val scheme = (if (night) darkColorScheme() else lightColorScheme()).copy(
        primary = c.link, onPrimary = c.bar, background = c.canvas, onBackground = c.ink, surface = c.bar, onSurface = c.ink,
        onSurfaceVariant = c.quiet, surfaceContainer = c.bar, surfaceContainerHigh = c.bar, surfaceContainerHighest = c.field,
        error = c.danger, outline = c.quiet, outlineVariant = c.staff,
        // Raised things keep their color, Material would mix its purple into it.
        surfaceTint = c.bar,
    )
    val context = LocalContext.current
    val links = object : UriHandler {
        override fun openUri(uri: String) {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri))) }.onFailure { say(context, "No app on this phone can open it") }
        }
    }
    CompositionLocalProvider(LocalPalette provides c, LocalUriHandler provides links, LocalContentColor provides c.ink) {
        MaterialTheme(scheme, typography = Typography(bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 22.sp)), content = content)
    }
}

/** The same drawings as web/src/ui/Icon.svelte. */
object Icons {
    val send = icon("M2.5 13 18.5 5l-5 16-3.5-6.5zM10 14.5 18.5 5")
    val plus = icon("M12 5v14M5 12h14")
    val minus = icon("M5 12h14")
    val pin = icon("M12 21c-4-4.500-6.500-7.500-6.500-11a6.500 6.500 0 0 1 13 0c0 3.500-2.500 6.500-6.500 11M12 12.500a2.500 2.500 0 1 0 0-5 2.500 2.500 0 0 0 0 5")
    val muted = icon("M4 9.500v5h3.500L12 18.500v-13L7.500 9.500zM16 9.500l5 5M21 9.500l-5 5")
    val stop = icon("M7 7h10v10H7z")
    val search = icon("M10.5 17a6.5 6.5 0 1 0 0-13 6.5 6.5 0 0 0 0 13M20 20l-4.8-4.8")
    val settings = icon("M4 7h9M17 7h3M4 17h3M11 17h9M15 9.2a2.2 2.2 0 1 0 0-4.4 2.2 2.2 0 0 0 0 4.4M9 19.2a2.2 2.2 0 1 0 0-4.4 2.2 2.2 0 0 0 0 4.4")
    val close = icon("M6 6l12 12M18 6 6 18")
    val back = icon("M19 12H5M11 6l-6 6 6 6")
    val next = icon("M9 6l6 6-6 6")
    val down = icon("M12 5v14M6 13l6 6 6-6")
    val older = icon("M5 15.5l7-7 7 7")
    val newer = icon("M5 8.5l7 7 7-7")
    val calendar = icon("M4 6h16v14H4zM4 10.5h16M8.5 3.5V8M15.5 3.5V8")
    val check = icon("m5 12.5 4.5 4.5L19 7.5")
    val clock = icon("M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18M12 7v5l3 2")
    val tack = icon("M15 4.5l-4 4-4 1.5-1.5 1.5 7 7 1.5-1.5 1.5-4 4-4M9 15l-4.5 4.5M14.5 4 20 9.5")
    val bell = icon("M6 16.5V11a6 6 0 0 1 12 0v5.5l1.5 1.5h-15zM10 20.5h4")
    val alert = icon("M12 8v5M12 16.5v.01M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18")
    val copy = icon("M9 9h11v11H9zM15 9V4H4v11h5")
    val edit = icon("M4 20l1-4L16.5 4.5l3 3L8 19z")
    val archive = icon("M4 5h16v4H4zM5.500 9v10.500h13V9M10 13h4")
    val unarchive = icon("M4 5h16v4H4zM5.500 9v10.500h13V9M12 16.500v-5M9.500 13.500l2.500-2.500 2.500 2.500")
    val trash = icon("M5 7h14M10 7V4h4v3M7 7l1 13h8l1-13")
    val download = icon("M12 4v11M7 11l5 5 5-5M5 20h14")
    val select = icon("M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18M8 12.5l3 3 5-6")
    val link = icon("M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1")
    val file = icon("M6 3h8l4 4v14H6zM14 3v4h4")
    val checklist = icon("M4 6.500l1.500 1.500L8.500 5M4 16.500l1.500 1.500 3-3M12 7h8M12 17h8")
    val poll = icon("M5 20v-7M12 20V4M19 20v-11")
    val snippet = icon("M5 4h14v16H5zM8.500 8.500h7M8.500 12h7M8.500 15.500h4")
    val list = icon("M9 6.500h11M9 12h11M9 17.500h11M4.500 6.500v.01M4.500 12v.01M4.500 17.500v.01")
    val code = icon("M8.500 7l-5 5 5 5M15.500 7l5 5-5 5")
    val table = icon("M4 6.500a1.500 1.500 0 0 1 1.500-1.500h13a1.500 1.500 0 0 1 1.500 1.500v11a1.500 1.500 0 0 1-1.500 1.500h-13A1.500 1.500 0 0 1 4 17.500zM4 10h16M4 14.500h16M12 10v9")
    val quote = icon("M5 5v14M10 7h10M10 12h10M10 17h6")
    val expand = icon("M14 4h6v6M20 4l-7 7M10 20H4v-6M4 20l7-7")
    val read = icon("M2.500 12S6 5.500 12 5.500 21.500 12 21.500 12 18 18.500 12 18.500 2.500 12 2.500 12M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6")
    val square = icon("M7 4.500h10a2.500 2.500 0 0 1 2.500 2.500v10a2.500 2.500 0 0 1-2.500 2.500H7A2.500 2.500 0 0 1 4.500 17V7A2.500 2.500 0 0 1 7 4.500")
    val share = icon("M12 15V4M8 8l4-4 4 4M6 12v8h12v-8")
    val photo = icon("M4 5h16v14H4zM4 16l5-5 4 4 3-3 4 4M15.5 9.5v.01")
    val camera = icon("M4 8h3l2-3h6l2 3h3v11H4zM12 16.500a3.500 3.500 0 1 0 0-7 3.500 3.500 0 0 0 0 7")
    val play = icon("M8 5v14l11-7z", filled = true)
    val pause = icon("M9 6v12M15 6v12")
    val text = icon("M5 7h14M5 12h14M5 17h8")
    val mic = icon("M12 15a3.5 3.5 0 0 0 3.5-3.5v-5a3.5 3.5 0 0 0-7 0v5A3.5 3.5 0 0 0 12 15M5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3")
    val lock = icon("M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3")
    val home = icon("M3 13 13.5 4M21 13 10.5 4M6 10.5V20h12v-9.5")
    val retry = icon("M19 12a7 7 0 1 1-2-5M19 4v4h-4")

    val crop = icon("M7 2.500V17h14.500M2.500 7H17v14.500")
    val rotate = icon("M20 12a8 8 0 1 1-2.500-5.800M20 3.500v4.500h-4.500")
    val brush = icon("M9.500 14.500 19 4.500l1.500 1.500-9.500 10M9.500 14.500c-3 0-3.500 2-3.500 3.500S5 20.500 3.500 20.500c4 1 8 0 7.500-4z")
    val letters = icon("M5 7V5h14v2M12 5v14M9 19h6")
    val undo = icon("M8.500 5 4 9.500 8.500 14M4 9.500h10a5.500 5.500 0 0 1 0 11h-4")

    private fun icon(path: String, filled: Boolean = false) = lazy(LazyThreadSafetyMode.NONE) {
        val brush = SolidColor(Color.Black)
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(
                addPathNodes(path),
                fill = brush.takeIf { filled },
                stroke = brush,
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ).build()
    }
}
