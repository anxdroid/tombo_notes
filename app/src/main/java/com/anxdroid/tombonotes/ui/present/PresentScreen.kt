package com.anxdroid.tombonotes.ui.present

import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anxdroid.tombonotes.core.present.CastController
import com.anxdroid.tombonotes.core.present.NoteImages
import com.anxdroid.tombonotes.core.present.NotePager
import com.anxdroid.tombonotes.core.present.NoteScreenPresentation
import com.anxdroid.tombonotes.core.present.NoteSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Presentazione della nota a schermate 16:9. Sul tablet a schermo intero (pulita per Smart View / Miracast in
 * duplicazione); in più può mandare la schermata corrente a uno schermo secondario (Presentation, Miracast esteso)
 * o a un Chromecast / Google TV. Scorrimento o frecce per cambiare schermata.
 */
@Composable
fun PresentScreen(note: NoteSnapshot, onClose: () -> Unit) {
    val context = LocalContext.current
    var pages by remember { mutableStateOf<List<Bitmap>?>(null) }
    var jpegs by remember { mutableStateOf<List<ByteArray>>(emptyList()) }
    var index by remember { mutableIntStateOf(0) }
    var transmit by remember { mutableStateOf(false) }
    var secondary by remember { mutableStateOf<NoteScreenPresentation?>(null) }
    var display by remember { mutableStateOf(NoteScreenPresentation.findDisplay(context)) }
    val cast = remember { CastController(context.applicationContext) }
    val castName by cast.connected.collectAsState()

    LaunchedEffect(note) {
        val rendered = withContext(Dispatchers.Default) { NotePager().render(note) }
        pages = rendered
        index = index.coerceAtMost(rendered.lastIndex)
        jpegs = withContext(Dispatchers.Default) { rendered.map { NoteImages.jpeg(it) } }
        cast.publish(note.title, jpegs, index)
    }
    // Schermata corrente verso gli schermi esterni
    LaunchedEffect(index, pages, secondary) {
        val p = pages?.getOrNull(index) ?: return@LaunchedEffect
        secondary?.show(p)
        if (jpegs.isNotEmpty()) cast.show(index)
    }
    // Schermo secondario (Miracast esteso, HDMI): mostrato appena collegato
    DisposableEffect(Unit) {
        val dm = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) { display = NoteScreenPresentation.findDisplay(context) }
            override fun onDisplayRemoved(id: Int) {
                display = NoteScreenPresentation.findDisplay(context)
                if (secondary?.display?.displayId == id) { secondary?.dismiss(); secondary = null }
            }
            override fun onDisplayChanged(id: Int) = Unit
        }
        dm.registerDisplayListener(listener, null)
        cast.start()
        val window = (context as? android.app.Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            dm.unregisterDisplayListener(listener)
            secondary?.dismiss()
            cast.release()
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    LaunchedEffect(display) {
        val d = display
        if (d != null && secondary == null) secondary = NoteScreenPresentation(context, d).also { it.show() }
    }

    fun go(delta: Int) { pages?.let { index = (index + delta).coerceIn(0, it.lastIndex) } }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        BackHandler(onBack = onClose)
        Box(Modifier.fillMaxSize().background(Color.Black)
            .pointerInput(Unit) {
                var total = 0f
                detectHorizontalDragGestures(onDragStart = { total = 0f }, onDragEnd = { if (total < -80) go(1) else if (total > 80) go(-1) }) { _, d -> total += d }
            }) {
            val p = pages
            if (p == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
            else Image(p[index].asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)

            // Barra superiore: chiudi, stato della trasmissione, trasmetti
            Row(Modifier.fillMaxWidth().background(Color(0x88000000)).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Chiudi", tint = Color.White) }
                Text(
                    when {
                        castName != null -> "Trasmissione su $castName"
                        secondary != null -> "Schermo esterno collegato"
                        else -> note.title
                    },
                    color = Color.White, modifier = Modifier.weight(1f), maxLines = 1,
                )
                Text(p?.let { "${index + 1} / ${it.size}" } ?: "", color = Color.White)
                IconButton(onClick = { transmit = true }) {
                    Icon(if (castName != null || secondary != null) Icons.Default.CastConnected else Icons.Default.Cast, "Trasmetti", tint = Color.White)
                }
            }
            // Frecce
            Row(Modifier.align(Alignment.BottomCenter).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                IconButton(onClick = { go(-1) }, enabled = index > 0) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Precedente", tint = Color.White, modifier = Modifier.size(40.dp)) }
                IconButton(onClick = { go(1) }, enabled = p != null && index < p.lastIndex) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Successiva", tint = Color.White, modifier = Modifier.size(40.dp)) }
            }
        }
        if (transmit) TransmitDialog(cast, secondary != null, display != null,
            onToggleSecondary = {
                if (secondary != null) { secondary?.dismiss(); secondary = null }
                else display?.let { d -> secondary = NoteScreenPresentation(context, d).also { it.show() } }
            },
            onMirror = { NoteScreenPresentation.openSystemCast(context) },
            onDismiss = { transmit = false })
    }
}

@Composable
private fun TransmitDialog(
    cast: CastController,
    secondaryOn: Boolean,
    displayAvailable: Boolean,
    onToggleSecondary: () -> Unit,
    onMirror: () -> Unit,
    onDismiss: () -> Unit,
) {
    val devices by cast.devices.collectAsState()
    val connected by cast.connected.collectAsState()
    val error by cast.error.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trasmetti la nota") },
        text = {
            Column {
                Text("Chromecast / Google TV", style = MaterialTheme.typography.titleSmall)
                if (connected != null) {
                    ListItem(headlineContent = { Text(connected!!) }, supportingContent = { Text("Collegato · tocca per scollegare") },
                        leadingContent = { Icon(Icons.Default.CastConnected, null) }, modifier = Modifier.clickable { cast.disconnect() })
                } else if (devices.isEmpty()) {
                    Text(error ?: "Ricerca dei dispositivi sulla rete…", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(vertical = 8.dp))
                } else devices.forEach { d ->
                    ListItem(headlineContent = { Text(d.name) }, supportingContent = d.description?.let { { Text(it) } },
                        leadingContent = { Icon(Icons.Default.Cast, null) }, modifier = Modifier.clickable { cast.connect(d.id) })
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                ListItem(
                    headlineContent = { Text("Schermo esterno (Miracast, HDMI)") },
                    supportingContent = {
                        Text(when {
                            secondaryOn -> "Attivo · tocca per tornare al solo tablet"
                            displayAvailable -> "Collegato · tocca per mostrare la nota"
                            else -> "Nessuno schermo esteso collegato"
                        })
                    },
                    leadingContent = { Icon(Icons.Default.Tv, null) },
                    modifier = if (displayAvailable || secondaryOn) Modifier.clickable { onToggleSecondary() } else Modifier,
                )
                ListItem(
                    headlineContent = { Text("Duplica lo schermo (Smart View, Miracast)") },
                    supportingContent = { Text("Apre la trasmissione di sistema; questa vista a schermo intero apparirà sulla TV") },
                    leadingContent = { Icon(Icons.Default.ScreenShare, null) },
                    modifier = Modifier.clickable { onMirror(); onDismiss() },
                )
                Spacer(Modifier.size(4.dp))
                Text("Al Chromecast le schermate arrivano dalla rete locale, solo durante la trasmissione e solo al dispositivo scelto.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
}
