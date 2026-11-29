package com.anxdroid.tombonotes.ui.drawing

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.outlined.AutoFixNormal
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.Canvas
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.core.ink.InkRenderer

val InkPalette = listOf(
    Color(0xFF1A1A1A), Color(0xFF5F6368), Color(0xFFE53935), Color(0xFFFB8C00),
    Color(0xFFFDD835), Color(0xFF43A047), Color(0xFF1E88E5), Color(0xFF8E24AA),
)

/**
 * Editor a schermo intero per un disegno. Restituisce il documento aggiornato con [onDone];
 * [onCancel] scarta le modifiche.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DrawingScreen(
    initial: InkDocument?,
    background: android.graphics.Bitmap? = null,
    fingerDrawing: Boolean,
    onFingerDrawingChange: (Boolean) -> Unit,
    onDone: (InkDocument) -> Unit,
    onCancel: () -> Unit,
) {
    var tool by remember { mutableStateOf(DrawTool.Pen) }
    var color by remember { mutableIntStateOf(InkPalette[0].toArgb()) }
    var size by remember { mutableFloatStateOf(4f) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var hasSelection by remember { mutableStateOf(false) }
    var imageSelected by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf<DrawingCanvasView?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Immagine da posizionare sul foglio: compressa (max 1600 px, JPEG 85) e incorporata nel .tink.
    val pickImage = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) scope.launch {
            val jpeg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { compressForSheet(context.contentResolver, uri) }
            if (jpeg != null) { view?.addImage(jpeg); tool = DrawTool.Objects }
        }
    }

    // Icone nel foglio: audio (registrato qui) e posizione (GPS). Toccandole parte l'audio o si apre la mappa.
    var activeMarker by remember { mutableStateOf<com.anxdroid.tombonotes.core.ink.InkImage?>(null) }
    var locating by remember { mutableStateOf(false) }
    var recordStart by remember { mutableStateOf<Long?>(null) }
    val recorder = remember { com.anxdroid.tombonotes.core.media.ClipRecorder(context) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { recorder.cancel() } }
    fun toast(msg: String) = android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
    fun addHere() {
        if (locating) return
        locating = true
        scope.launch {
            val fix = com.anxdroid.tombonotes.core.geo.LocationProvider.current(context)
            locating = false
            if (fix == null) { toast("Posizione non disponibile: controlla che il GPS sia attivo"); return@launch }
            view?.addMarker { cx, cy ->
                com.anxdroid.tombonotes.core.ink.InkImage.place(java.util.UUID.randomUUID().toString(), fix.latitude, fix.longitude, "", cx, cy)
            }
            tool = DrawTool.Objects
        }
    }
    val locationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { granted -> if (granted.values.any { it }) addHere() else toast("Serve il permesso di posizione") }
    fun toggleRecording() {
        if (recordStart != null) {
            recordStart = null
            val bytes = recorder.stop()
            if (bytes == null) { toast("Registrazione troppo breve"); return }
            view?.addMarker { cx, cy -> com.anxdroid.tombonotes.core.ink.InkImage.audio(java.util.UUID.randomUUID().toString(), bytes, cx, cy) }
            tool = DrawTool.Objects
        } else recorder.start().onSuccess { recordStart = System.currentTimeMillis() }.onFailure { toast("Impossibile registrare: ${it.message}") }
    }
    val micPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) toggleRecording() else toast("Serve il permesso del microfono") }

    com.anxdroid.tombonotes.ui.common.MarkerActionHost(activeMarker) { activeMarker = null }

    Dialog(
        onDismissRequest = { view?.let { onDone(it.document()) } ?: onCancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (background != null) "Scrivi sulla foto" else "Disegno") },
                    navigationIcon = {
                        IconButton(onClick = onCancel) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Annulla") }
                    },
                    actions = {
                        IconButton(onClick = { view?.undo() }, enabled = canUndo) { Icon(Icons.AutoMirrored.Filled.Undo, "Annulla tratto") }
                        IconButton(onClick = { view?.redo() }, enabled = canRedo) { Icon(Icons.AutoMirrored.Filled.Redo, "Ripeti") }
                        IconButton(onClick = { view?.clearAll() }) { Icon(Icons.Default.DeleteSweep, "Cancella tutto") }
                        TextButton(onClick = { view?.let { onDone(it.document()) } }) {
                            Icon(Icons.Default.Check, null); Spacer(Modifier.width(4.dp)); Text("Fatto")
                        }
                    },
                )
            },
            bottomBar = {
                Surface(tonalElevation = 3.dp) {
                    Column(Modifier.navigationBarsPadding().padding(horizontal = 8.dp, vertical = 6.dp)) {
                        if (imageSelected && tool == DrawTool.Objects) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Elemento: trascina per spostare, ● in basso a destra per ridimensionare, ● in alto per ruotare. Tocca un'icona audio o posizione per riprodurla o aprire la mappa",
                                    style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                IconButton(onClick = { view?.deleteSelectedImage() }) { Icon(Icons.Default.Delete, "Elimina elemento") }
                            }
                        }
                        if (hasSelection) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Selezione:", style = MaterialTheme.typography.labelLarge)
                                Spacer(Modifier.width(8.dp))
                                InkPalette.forEach { c ->
                                    ColorDot(c, selected = false) { view?.recolorSelection(c.toArgb()) }
                                }
                                IconButton(onClick = { view?.deleteSelection() }) { Icon(Icons.Default.Delete, "Elimina selezione") }
                            }
                        }
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            ToolButton(tool == DrawTool.Pen, Icons.Default.Draw, "Penna") { tool = DrawTool.Pen }
                            ToolButton(tool == DrawTool.Marker, Icons.Default.Brush, "Pennarello") { tool = DrawTool.Marker }
                            ToolButton(tool == DrawTool.Highlighter, Icons.Default.Highlight, "Evidenziatore") { tool = DrawTool.Highlighter }
                            ToolButton(tool == DrawTool.Eraser, Icons.Outlined.AutoFixNormal, "Gomma") { tool = DrawTool.Eraser }
                            ToolButton(tool == DrawTool.Lasso, Icons.Default.Gesture, "Lazo") { tool = DrawTool.Lasso }
                            ToolButton(tool == DrawTool.Objects, Icons.Default.OpenWith, "Oggetti (sposta, ridimensiona, ruota)") { tool = DrawTool.Objects }
                            IconButton(onClick = {
                                pickImage.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }) { Icon(Icons.Default.AddPhotoAlternate, "Inserisci immagine nel foglio") }
                            IconButton(onClick = {
                                if (recordStart != null || androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                                    android.content.pm.PackageManager.PERMISSION_GRANTED) toggleRecording()
                                else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                            }) {
                                if (recordStart != null) Icon(Icons.Default.Stop, "Ferma e inserisci l'audio nel foglio", tint = Color(0xFFE53935))
                                else Icon(Icons.Default.Mic, "Registra un audio nel foglio")
                            }
                            IconButton(enabled = !locating, onClick = {
                                if (com.anxdroid.tombonotes.core.geo.LocationProvider.hasPermission(context)) addHere()
                                else locationPermission.launch(com.anxdroid.tombonotes.core.geo.LocationProvider.PERMISSIONS)
                            }) { Icon(Icons.Default.AddLocationAlt, "Aggiungi la posizione nel foglio") }
                            ToolButton(fingerDrawing, Icons.Default.PanTool, "Disegna con le dita") { onFingerDrawingChange(!fingerDrawing) }
                            Spacer(Modifier.width(8.dp))
                            InkPalette.forEach { c -> ColorDot(c, selected = c.toArgb() == color) { color = c.toArgb() } }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Spessore", style = MaterialTheme.typography.labelMedium)
                            Slider(value = size, onValueChange = { size = it }, valueRange = 1f..20f, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize().background(Color.White)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        DrawingCanvasView(ctx).apply {
                            initial?.let(::setDocument)
                            photo = background
                            onHistoryChanged = { u, r -> canUndo = u; canRedo = r }
                            onSelectionChanged = { hasSelection = it }
                            onImageSelected = { imageSelected = it }
                            onMarkerActivated = { activeMarker = it }
                            onPenButtonHoverClick = { tool = if (tool == DrawTool.Eraser) DrawTool.Pen else DrawTool.Eraser }
                            view = this
                        }
                    },
                    update = {
                        it.tool = tool
                        it.colorArgb = color
                        it.brushSize = size
                        it.fingerDrawing = fingerDrawing
                    },
                )
            }
        }
    }
}

@Composable
private fun ToolButton(selected: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    FilledIconToggleButton(checked = selected, onCheckedChange = { onClick() }) { Icon(icon, label) }
}

@Composable
private fun ColorDot(color: Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .padding(3.dp)
            .size(if (selected) 30.dp else 26.dp)
            .clip(CircleShape)
            .background(color)
            .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else Color.LightGray, CircleShape)
            .clickable(onClick = onClick),
    )
}

/** Anteprima vettoriale (non bitmap) di un disegno, ritagliata all'area effettivamente usata. */
@Composable
fun InkPreview(doc: InkDocument, modifier: Modifier = Modifier, maxHeightFraction: Float = 1.4f) {
    // Ritaglia verticalmente all'area disegnata (con margine), come le anteprime di Samsung Notes.
    val top = doc.previewTop()
    val usedHeight = (doc.contentBottom() + 24f - top).coerceAtLeast(120f).coerceAtMost(doc.width * maxHeightFraction)
    Canvas(
        modifier
            .fillMaxWidth()
            .aspectRatio(doc.width / usedHeight)
            .graphicsLayer { clip = true },
    ) {
        val scale = size.width / doc.width
        drawIntoCanvas { InkRenderer.draw(it.nativeCanvas, doc, scale, offsetY = top) }
    }
}

@Composable
fun InkPlaceholder(modifier: Modifier = Modifier, text: String = "Caricamento disegno…") {
    Box(modifier.fillMaxWidth().height(120.dp).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}


/** Annotazione sovrapposta a una foto: stessa scala della tela (larghezza logica), nessun ritaglio. */
@Composable
fun InkOverlay(doc: InkDocument, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val scale = size.width / doc.width
        drawIntoCanvas { InkRenderer.draw(it.nativeCanvas, doc, scale) }
    }
}


/** Ridimensiona (lato max 1600 px, rispettando l'orientamento EXIF) e comprime in JPEG un'immagine per il foglio. */
private fun compressForSheet(resolver: android.content.ContentResolver, uri: android.net.Uri): ByteArray? = runCatching {
    if (android.os.Build.VERSION.SDK_INT < 28) {
        // Android 8: niente ImageDecoder → BitmapFactory con campionamento (senza correzione EXIF).
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3200) sample *= 2
        val bmp = resolver.openInputStream(uri)!!.use {
            android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
        }!!
        val f = minOf(1f, 1600f / maxOf(bmp.width, bmp.height))
        val scaled = if (f < 1f) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt(), (bmp.height * f).toInt(), true) else bmp
        return@runCatching java.io.ByteArrayOutputStream().also { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }
    val source = android.graphics.ImageDecoder.createSource(resolver, uri)
    val bmp = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val max = maxOf(info.size.width, info.size.height)
        if (max > 1600) { val f = 1600f / max; decoder.setTargetSize((info.size.width * f).toInt(), (info.size.height * f).toInt()) }
        decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
    }
    java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
}.getOrNull()
