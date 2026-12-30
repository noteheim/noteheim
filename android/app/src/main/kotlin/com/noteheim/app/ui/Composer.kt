package com.noteheim.app.ui

import android.net.Uri
import android.view.WindowManager.LayoutParams
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.TakePicture
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.DropdownMenuPopupPositionProvider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import com.noteheim.app.Repo
import com.noteheim.app.Staged
import com.noteheim.app.blur
import com.noteheim.app.estimate
import com.noteheim.app.formatDuration
import com.noteheim.app.formatSize
import com.noteheim.app.isLong
import com.noteheim.app.pick
import com.noteheim.app.plain
import kotlinx.coroutines.flow.first
import java.io.File

@Composable
fun Composer(ui: Ui, sent: () -> Unit) {
    val c = LocalPalette.current
    val context = LocalContext.current
    val focus = remember { FocusRequester() }
    fun add(uris: List<Uri>) = ui.add(context.applicationContext, uris)
    fun submit() {
        if (ui.submit()) sent()
    }

    val memo = rememberMemo(sent) { ui.staged += Staged(it) }

    val window = LocalWindowInfo.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(ui.editing) {
        if (ui.editing == null) return@LaunchedEffect
        focus.requestFocus()
        // The menu keeps the keyboard away until it has faded out.
        snapshotFlow { window.isWindowFocused }.first { it }
        keyboard?.show()
    }

    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
        Coming(ui.editing) { m ->
            Row(Modifier.padding(start = 16.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Icon(Icons.edit.value, null, Modifier.size(20.dp), c.link)
                Text("Editing: ${m.body}", Modifier.weight(1f), c.link, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton({ ui.edit(null) }) { Icon(Icons.close.value, "Cancel editing", Modifier.size(20.dp), c.link) }
            }
        }
        Coming(if (ui.staged.isEmpty() && ui.preparing == 0) null else ui.staged.toList() to ui.preparing) { (staged, preparing) -> Column {
            LazyRow(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp)) {
                items(staged, { it.file.id }) { Box(Modifier.animateItem()) { Waiting(it, ui.compress, it in ui.staged && it !in ui.redone, { if (it.video) ui.video = it else ui.photo = PhotoEditor(it) }) { ui.unstage(it) } } }
                if (preparing > 0) item("reading") { Tile(Modifier.animateItem()) { Text("Reading…", Modifier.align(Alignment.Center), c.quiet, fontSize = 12.sp) } }
            }
            Coming(staged.filter { it.source != null || it.video }.ifEmpty { null }) { seen ->
                val before = formatSize(seen.sumOf { (it.source ?: it.file).size })
                val after = formatSize(seen.sumOf { s -> s.pick()?.let { minOf(s.file.size, it.estimate(s.file.duration!!)) } ?: s.file.size })
                Row(
                    Modifier.toggleable(ui.compress, ui.staged.isNotEmpty(), Role.Checkbox) { ui.compress = it }.heightIn(min = 44.dp).padding(horizontal = 14.dp),
                    Arrangement.spacedBy(10.dp),
                    Alignment.CenterVertically,
                ) {
                    Tick(ui.compress)
                    Text("Compress " + listOfNotNull("images".takeIf { seen.any { !it.video } }, "videos".takeIf { seen.any { it.video } }).joinToString(" and "), color = c.ink, fontSize = 15.sp)
                    Text(if (!ui.compress) "Sent as files, $before" else if (before == after) "" else (if (seen.any { it.video }) "about " else "") + "$after instead of $before", color = c.quiet, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } }
        Row(Modifier.padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.Bottom) {
            Box(Modifier.weight(1f), Alignment.BottomStart) {
                val recording = memo.recording
                // The text field stays under it, or the keyboard would close and move everything under the finger.
                Row(if (recording == null) Modifier else Modifier.clearAndSetSemantics {}, verticalAlignment = Alignment.Bottom) {
                    Add(ui, ::add, sent)
                    BasicTextField(
                        ui.text,
                        Modifier.weight(1f).animateContentSize(tween(120)).heightIn(min = 48.dp, max = 240.dp).padding(horizontal = 4.dp, vertical = 13.dp)
                            .focusRequester(focus)
                            .semantics { contentDescription = "Note" }
                            .onPreviewKeyEvent {
                                // Only hardware keyboards get here. The one on the screen adds a line, as people expect on a phone.
                                if (it.key != Key.Enter || it.isShiftPressed) return@onPreviewKeyEvent false
                                if (it.type == KeyEventType.KeyDown) submit()
                                true
                            },
                        // The same style as the placeholder has, or the height would change with the first letter.
                        textStyle = LocalTextStyle.current.merge(color = c.ink, fontSize = 16.sp),
                        cursorBrush = SolidColor(c.link),
                        inputTransformation = { if (memo.recording != null) revertAllChanges() },
                        lineLimits = TextFieldLineLimits.MultiLine(),
                        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
                        decorator = { field ->
                            if (ui.text.text.isEmpty()) Text(if (ui.staged.isEmpty()) "Write a note" else "Add a caption", color = c.quiet, fontSize = 16.sp)
                            field()
                        },
                    )
                    if (ui.editing == null && ui.staged.isEmpty() && ui.preparing == 0 && isLong(ui.text.text))
                        IconButton(ui::expand) { Icon(Icons.expand.value, "Open as a snippet", Modifier.size(20.dp), c.quiet) }
                }
                if (recording != null) MemoBar(memo, recording, Modifier.matchParentSize().then(arriving()))
            }
            AnimatedContent(memo.recording != null || ui.empty, transitionSpec = {
                ContentTransform(fadeIn(tween(120)) + scaleIn(tween(150), .6f), fadeOut(tween(90)) + scaleOut(tween(120), .6f), sizeTransform = null)
            }, label = "button") { mic ->
                if (mic) MemoButton(memo) else IconButton(
                    ::submit,
                    enabled = ui.ready,
                    colors = IconButtonDefaults.iconButtonColors(Marigold, OnMarigold, Color.Transparent, c.quiet),
                ) { Icon((if (ui.editing != null) Icons.check else Icons.send).value, if (ui.editing != null) "Save changes" else "Save") }
            }
        }
    }
}

@Composable
private fun Add(ui: Ui, add: (List<Uri>) -> Unit, sent: () -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var locating by rememberSaveable { mutableStateOf(false) }
    var photo by rememberSaveable { mutableStateOf<Uri?>(null) }
    val pictures = rememberLauncherForActivityResult(PickMultipleVisualMedia(), add)
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments(), add)
    val camera = rememberLauncherForActivityResult(TakePicture()) { ok -> if (ok) photo?.let { add(listOf(it)) } }
    Box {
        val turn by animateFloatAsState(if (open) 45f else 0f)
        IconButton({ open = true }) { Icon(Icons.plus.value, "Add", Modifier.rotate(turn), LocalPalette.current.quiet) }
        DropdownMenuPopup(open, { open = false }, popupPositionProvider = Above, properties = KeepsKeyboard) {
            Surface(shape = MenuDefaults.shape, color = MenuDefaults.containerColor, shadowElevation = MenuDefaults.ShadowElevation) {
                Column(Modifier.width(IntrinsicSize.Max).padding(vertical = 8.dp)) {
                    fun choose(run: () -> Unit) = {
                        open = false
                        run()
                    }
                    Item(Icons.photo, "Photos and videos", choose { pictures.launch(PickVisualMediaRequest()) })
                    Item(Icons.file, "Files", choose { files.launch(arrayOf("*/*")) })
                    Item(Icons.camera, "Camera", choose {
                        val dir = File(context.cacheDir, "camera").apply { deleteRecursively(); mkdirs() }
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", File(dir, "photo-${System.currentTimeMillis()}.jpg"))
                        photo = uri
                        runCatching { camera.launch(uri) }.onFailure { say(context, "There is no camera app") }
                    })
                    Item(Icons.checklist, "Checklist", choose { ui.openList() })
                    Item(Icons.snippet, "Snippet", choose { ui.openSnippet() })
                    if (!Repo.local) Item(Icons.poll, "Poll", choose { ui.poll = PollEditor() })
                    Item(Icons.pin, "Location", choose { locating = true })
                }
            }
        }
    }
    if (locating) Locate({ ui.plans = "live" }, sent) { locating = false }
}

/** Right on top of the button. The usual menu measures the window without the system bars, but the button with them, and ends up too high. */
private object Above : DropdownMenuPopupPositionProvider {
    override val transformOrigin = TransformOrigin(0f, 1f)
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) = IntOffset(
        if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width,
        anchorBounds.top - popupContentSize.height,
    )
}

/** Closing the keyboard would move the button away from under the menu. */
private val KeepsKeyboard = PopupProperties(LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or LayoutParams.FLAG_ALT_FOCUSABLE_IM)

@Composable
fun Item(icon: Lazy<androidx.compose.ui.graphics.vector.ImageVector>, label: String, click: () -> Unit, danger: Boolean = false) {
    val color = if (danger) LocalPalette.current.danger else LocalPalette.current.ink
    DropdownMenuItem({ Text(label, color = color, fontSize = 16.sp) }, click, leadingIcon = { Icon(icon.value, null, Modifier.size(20.dp), color) })
}

@Composable
private fun Tile(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) =
    Box(modifier.size(84.dp).clip(RoundedCornerShape(10.dp)).background(LocalPalette.current.field), content = content)

@Composable
private fun Waiting(s: Staged, compress: Boolean, ready: Boolean, change: () -> Unit, remove: () -> Unit) = Tile {
    val c = LocalPalette.current
    val f = if (compress) s.file else s.source ?: s.file.plain()
    if (f.isVisual) {
        blur(f.thumbhash)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        // Remembered, because the files are gone when it was sent and is on its way out.
        AsyncImage(remember(f.id) { Repo.thumbnail(f.id).takeIf { it.exists() } ?: Repo.original(f.id) }, f.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (s.photo) Box(Modifier.fillMaxSize().clickable(ready, onClickLabel = "Crop, rotate, draw or write on it", role = Role.Button, onClick = change)) {
            Icon(Icons.edit.value, "Edit ${f.name}", Modifier.align(Alignment.BottomStart).padding(5.dp).size(22.dp).background(Scrim, CircleShape).padding(4.dp), Color.White)
        }
        if (s.shapes.isNotEmpty()) Box(Modifier.fillMaxSize().clickable(ready, onClickLabel = "Choose the quality", role = Role.Button, onClick = change)) {
            Row(
                Modifier.align(Alignment.BottomStart).padding(5.dp).clip(CircleShape).background(Scrim).padding(start = 5.dp, end = 7.dp),
                Arrangement.spacedBy(3.dp),
                Alignment.CenterVertically,
            ) {
                Icon(Icons.settings.value, "Quality of ${f.name}", Modifier.size(14.dp), Color.White)
                Text(s.pick()?.let { "${it.short}p" } ?: "Original", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    } else {
        Column(Modifier.align(Alignment.BottomStart).padding(8.dp)) {
            Text(f.name, color = c.ink, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(f.duration?.let(::formatDuration) ?: formatSize(f.size), color = c.quiet, fontSize = 12.sp)
        }
    }
    IconButton(remove, Modifier.align(Alignment.TopEnd).size(32.dp)) {
        Icon(Icons.close.value, "Remove ${f.name}", Modifier.size(22.dp).background(Scrim, CircleShape).padding(4.dp), Color.White)
    }
}
