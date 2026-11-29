package com.anxdroid.tombonotes.ui.editor

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatStrikethrough
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.anxdroid.tombonotes.domain.NoteAttachment
import com.anxdroid.tombonotes.ui.common.FolderPickerDialog
import com.anxdroid.tombonotes.ui.common.formatDate
import com.anxdroid.tombonotes.ui.drawing.DrawingScreen
import com.anxdroid.tombonotes.ui.drawing.InkPlaceholder
import com.anxdroid.tombonotes.ui.drawing.InkPreview
import com.anxdroid.tombonotes.ui.share.ShareDialog
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(onClose: () -> Unit, vm: EditorViewModel = hiltViewModel()) {
    val state by vm.state.collectAsState()
    val inks by vm.inks.collectAsState()
    val images by vm.images.collectAsState()
    val mediaErrors by vm.mediaErrors.collectAsState()
    val folders by vm.folders.collectAsState()
    val fingerDrawing by vm.fingerDrawing.collectAsState()
    val presences by vm.presences.collectAsState()
    val context = LocalContext.current
    val activity = androidx.activity.compose.LocalActivity.current as? FragmentActivity
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var folderPicker by remember { mutableStateOf(false) }
    var share by remember { mutableStateOf(false) }
    var timeMachine by remember { mutableStateOf(false) }
    var presenting by remember { mutableStateOf<com.anxdroid.tombonotes.core.present.NoteSnapshot?>(null) }
    var exportTarget by remember { mutableStateOf<NoteAttachment?>(null) }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.startRecording(context) else vm.toast("Serve il permesso del microfono per le note audio")
    }
    val onMic: () -> Unit = {
        when {
            state.recordingSince != null -> vm.stopRecording()
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED -> vm.startRecording(context)
            else -> micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }
    var activeMarker by remember { mutableStateOf<com.anxdroid.tombonotes.core.ink.InkImage?>(null) }
    var locating by remember { mutableStateOf(false) }
    fun insertHere() {
        if (locating) return
        locating = true
        scope.launch {
            val fix = com.anxdroid.tombonotes.core.geo.LocationProvider.current(context)
            locating = false
            if (fix != null) vm.insertPlace(fix.latitude, fix.longitude)
            else vm.toast("Posizione non disponibile: controlla che il GPS sia attivo")
        }
    }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) insertHere() else vm.toast("Serve il permesso di posizione per aggiungere la mappa")
    }
    val onPlace: () -> Unit = {
        if (com.anxdroid.tombonotes.core.geo.LocationProvider.hasPermission(context)) insertHere()
        else locationPermission.launch(com.anxdroid.tombonotes.core.geo.LocationProvider.PERMISSIONS)
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { vm.insertImage(context.contentResolver, it) }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.attachFile(context.contentResolver, it) }
    }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val att = exportTarget
        if (uri != null && att != null) vm.exportAttachment(context.contentResolver, att, uri)
        exportTarget = null
    }

    LaunchedEffect(state.message) { state.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }
    LaunchedEffect(state.closed) { if (state.closed) onClose() }
    DisposableEffect(Unit) { onDispose { vm.onExit() } }
    BackHandler { scope.launch { vm.saveNow(); onClose() } }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = { scope.launch { vm.saveNow(); onClose() } }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Indietro")
                    }
                },
                actions = {
                    PresenceAvatars(presences)
                    if (state.pendingSync) Icon(Icons.Default.CloudUpload, "In attesa di sincronizzazione", Modifier.padding(end = 8.dp))
                    if (state.trashed) {
                        IconButton(onClick = vm::restore) { Icon(Icons.Default.RestoreFromTrash, "Ripristina") }
                        IconButton(onClick = vm::deleteForever) { Icon(Icons.Default.Delete, "Elimina definitivamente") }
                    } else if (!state.gated) {
                        IconButton(onClick = vm::toggleFavorite, enabled = state.editable) {
                            Icon(if (state.favorite) Icons.Default.Star else Icons.Default.StarBorder, "Preferito")
                        }
                        IconButton(onClick = vm::toggleLock, enabled = state.editable) {
                            Icon(if (state.locked) Icons.Default.Lock else Icons.Default.LockOpen, "Blocca nota")
                        }
                        IconButton(onClick = { scope.launch { if (vm.saveNow(force = true) != null) share = true } }) {
                            Icon(Icons.Default.Share, "Condividi")
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Altro") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("Sposta in cartella") }, leadingIcon = { Icon(Icons.Default.Folder, null) },
                                    onClick = { menu = false; folderPicker = true })
                                DropdownMenuItem(text = { Text("Presenta e trasmetti") }, leadingIcon = { Icon(Icons.Default.Cast, null) },
                                    onClick = { menu = false; scope.launch { presenting = vm.snapshot() } })
                                DropdownMenuItem(text = { Text("Stampa o salva PDF") }, leadingIcon = { Icon(Icons.Default.Print, null) },
                                    onClick = {
                                        menu = false
                                        scope.launch { activity?.let { a -> com.anxdroid.tombonotes.core.present.NotePrinter.print(a, vm.snapshot()) } }
                                    })
                                DropdownMenuItem(text = { Text("Time machine (versioni)") }, leadingIcon = { Icon(Icons.Default.History, null) },
                                    onClick = { menu = false; timeMachine = true })
                                DropdownMenuItem(text = { Text("Sposta nel cestino") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                                    onClick = { menu = false; vm.trash() })
                            }
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (state.editable && !state.gated) {
                EditorToolbar(
                    onHeading = vm::cycleHeading,
                    onBold = { vm.toggleInline("**") },
                    onItalic = { vm.toggleInline("*") },
                    onStrike = { vm.toggleInline("~~") },
                    onBullet = vm::toggleBullet,
                    onChecklist = vm::toggleChecklist,
                    onDraw = vm::startNewDrawing,
                    onImage = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    onAttach = { pickFile.launch(arrayOf("*/*")) },
                    recordingSince = state.recordingSince,
                    onMic = onMic,
                    onPlace = onPlace,
                    locating = locating,
                )
            }
        },
    ) { padding ->
        if (!state.loaded) return@Scaffold
        if (state.gated) {
            LockedNoteGate(
                modifier = Modifier.padding(padding),
                title = state.title,
                biometric = vm.canUseBiometric(),
                onBiometric = { activity?.let(vm::unlockWithBiometric) },
                onPassword = vm::unlockWithPassword,
            )
            return@Scaffold
        }

        // S Pen: tasto laterale premuto + tocco sulla nota = nuovo disegno (come Samsung Notes).
        LaunchedEffect(state.editable) {
            if (state.editable) com.anxdroid.tombonotes.core.ink.PenButtonEvents.taps.collect {
                if (vm.state.value.drawing == null) vm.startNewDrawing()
            }
        }
        LaunchedEffect(state.editable) {
            if (state.editable) com.anxdroid.tombonotes.core.ink.PenButtonEvents.hoverClicks.collect {
                if (vm.state.value.drawing == null) vm.startNewDrawing()
            }
        }
        val focusRequesters = remember { mutableStateMapOf<Long, FocusRequester>() }
        LaunchedEffect(state.focusRequest) {
            val (key, _) = state.focusRequest ?: return@LaunchedEffect
            runCatching { focusRequesters[key]?.requestFocus() }
            vm.consumeFocusRequest()
        }

        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                // niente imePadding qui: la bottomBar (toolbar) lo applica già e Scaffold lo propaga.
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            BasicTextField(
                value = state.title,
                onValueChange = vm::onTitleChange,
                enabled = state.editable,
                textStyle = MaterialTheme.typography.headlineSmall.copy(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                decorationBox = { inner ->
                    if (state.title.isEmpty()) Text("Titolo", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.outline)
                    inner()
                },
            )
            Text(
                listOfNotNull(
                    state.modified?.let(::formatDate),
                    folders.firstOrNull { it.id == state.folderId }?.path,
                    if (state.organizationId != null) "Condivisa" else null,
                    if (!state.editable && !state.trashed) "Sola lettura" else null,
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(12.dp))

            state.blocks.forEachIndexed { index, block ->
                presences.filter { it.block == index }.forEach { p -> PresenceLabel(p) }
                when (block) {
                    is NoteBlock.Text -> TextBlockRow(
                        block = block,
                        editable = state.editable,
                        focusRequester = focusRequesters.getOrPut(block.key) { FocusRequester() },
                        onValueChange = { vm.onValueChange(block.key, it) },
                        onFocus = { vm.onFocus(block.key) },
                        onBackspaceAtStart = { vm.onBackspaceAtStart(block.key) },
                        onToggleCheck = { vm.toggleCheck(block.key) },
                    )
                    is NoteBlock.Ink -> {
                        LaunchedEffect(block.inkId) { vm.loadInk(block.inkId) }
                        val inkDoc = inks[block.inkId]
                        MediaBlock(editable = state.editable, onClick = { vm.editDrawing(block.inkId) }, onDelete = { vm.deleteBlock(block.key) },
                            onTapAt = inkDoc?.takeIf { it.hasMarkers }?.let { d ->
                                { off, widthPx ->
                                    // dalle coordinate dell'anteprima (ritagliata in alto) a quelle del foglio
                                    val k = d.width / widthPx
                                    d.markerAt(off.x * k, off.y * k + d.previewTop())?.also { activeMarker = it } != null
                                }
                            }) {
                            val doc = inkDoc
                            when {
                                doc != null -> InkPreview(doc)
                                block.inkId in mediaErrors -> InkPlaceholder(text = "Disegno non disponibile (offline o file danneggiato)")
                                else -> InkPlaceholder()
                            }
                        }
                    }
                    is NoteBlock.Place -> com.anxdroid.tombonotes.ui.common.PlaceBlock(block.lat, block.lon, block.label,
                        editable = state.editable, onDelete = { vm.deleteBlock(block.key) })
                    is NoteBlock.Audio -> AudioBlock(block.audioId, vm, editable = state.editable, onDelete = { vm.deleteBlock(block.key) })
                    is NoteBlock.Image -> {
                        val annotId = com.anxdroid.tombonotes.domain.NoteMarkup.annotationInkId(block.imageId)
                        LaunchedEffect(block.imageId) { vm.loadImage(block.imageId); vm.loadInk(annotId) }
                        // Tocco sulla foto = scrivi sopra con la S Pen (livello vettoriale separato).
                        MediaBlock(editable = state.editable, onClick = { vm.startAnnotation(block.imageId) }, onDelete = { vm.deleteBlock(block.key) }) {
                            val bmp = images[block.imageId]
                            if (bmp != null) Box {
                                Image(bmp, null, Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                                inks[annotId]?.let { overlay -> com.anxdroid.tombonotes.ui.drawing.InkOverlay(overlay, Modifier.matchParentSize()) }
                            }
                            else InkPlaceholder(text = if (block.imageId in mediaErrors) "Immagine non disponibile" else "Caricamento immagine…")
                        }
                    }
                }
            }

            if (state.files.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("Allegati", style = MaterialTheme.typography.titleSmall)
                state.files.forEach { att ->
                    AttachmentRow(att, editable = state.editable,
                        onExport = { exportTarget = att; exportFile.launch(att.fileName) },
                        onDelete = { vm.deleteAttachment(att) })
                }
            }
            Spacer(Modifier.height(120.dp))
        }
    }

    state.drawing?.let { session ->
        DrawingScreen(
            initial = session.initial,
            background = session.backgroundImageId?.let { images[it] }?.asAndroidBitmap(),
            fingerDrawing = fingerDrawing,
            onFingerDrawingChange = { vm.setFingerDrawing(it) },
            onDone = vm::finishDrawing,
            onCancel = vm::cancelDrawing,
        )
    }
    com.anxdroid.tombonotes.ui.common.MarkerActionHost(activeMarker) { activeMarker = null }
    if (folderPicker) {
        FolderPickerDialog(folders = folders, current = state.folderId, onPick = { vm.moveToFolder(it); folderPicker = false }, onDismiss = { folderPicker = false })
    }
    if (timeMachine) TimeMachineDialog(vm, onDismiss = { timeMachine = false })
    presenting?.let { snap -> com.anxdroid.tombonotes.ui.present.PresentScreen(snap, onClose = { presenting = null }) }
    if (share) {
        state.noteId?.let { id -> ShareDialog(noteId = id, onDismiss = { share = false }) }
    }
}

@Composable
private fun TextBlockRow(
    block: NoteBlock.Text,
    editable: Boolean,
    focusRequester: FocusRequester,
    onValueChange: (androidx.compose.ui.text.input.TextFieldValue) -> Unit,
    onFocus: () -> Unit,
    onBackspaceAtStart: () -> Boolean,
    onToggleCheck: () -> Unit,
) {
    val base = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)
    val style: TextStyle = when (block.kind) {
        TextKind.H1 -> base.copy(fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 32.sp)
        TextKind.H2 -> base.copy(fontSize = 21.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp)
        TextKind.H3 -> base.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        TextKind.Check -> if (block.checked) base.copy(textDecoration = TextDecoration.LineThrough, color = MaterialTheme.colorScheme.outline) else base
        else -> base
    }
    val markerColor = MaterialTheme.colorScheme.outlineVariant
    val transformation = remember(markerColor) { InlineMarkdownTransformation(markerColor) }
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
        when (block.kind) {
            TextKind.Bullet -> Text("•", style = style, modifier = Modifier.padding(start = 4.dp, end = 10.dp))
            TextKind.Check -> Checkbox(checked = block.checked, onCheckedChange = { onToggleCheck() }, enabled = true, modifier = Modifier.size(28.dp).padding(end = 6.dp))
            else -> Unit
        }
        BasicTextField(
            value = block.value,
            onValueChange = onValueChange,
            enabled = editable,
            textStyle = style,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            visualTransformation = transformation,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 3.dp)
                .focusRequester(focusRequester)
                .onFocusChanged { if (it.isFocused) onFocus() }
                .onPreviewKeyEvent { e ->
                    e.type == KeyEventType.KeyDown && e.key == Key.Backspace &&
                        block.value.selection.collapsed && block.value.selection.start == 0 && onBackspaceAtStart()
                },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaBlock(
    editable: Boolean, onClick: () -> Unit, onDelete: () -> Unit,
    /** Se presente, il tocco passa prima di qui (offset in px, larghezza in px): true = gestito (es. icona audio/mappa). */
    onTapAt: ((androidx.compose.ui.geometry.Offset, Int) -> Boolean)? = null,
    content: @Composable () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val tapModifier = if (onTapAt == null) Modifier.combinedClickable(enabled = editable, onClick = onClick, onLongClick = { menu = true })
    else Modifier.pointerInput(onTapAt, editable) {
        detectTapGestures(
            onLongPress = { if (editable) menu = true },
            onTap = { off -> if (!onTapAt(off, size.width) && editable) onClick() },
        )
    }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .then(tapModifier),
    ) {
        Surface(tonalElevation = 1.dp, shape = RoundedCornerShape(12.dp)) { content() }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Elimina") }, leadingIcon = { Icon(Icons.Default.Delete, null) }, onClick = { menu = false; onDelete() })
        }
    }
}

@Composable
private fun AttachmentRow(att: NoteAttachment, editable: Boolean, onExport: () -> Unit, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        AssistChip(
            onClick = onExport,
            label = { Text(att.fileName + if (att.pending) " (in caricamento)" else "") },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null) },
            modifier = Modifier.weight(1f),
        )
        if (editable) IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Elimina allegato") }
    }
}

@Composable
private fun EditorToolbar(
    onHeading: () -> Unit, onBold: () -> Unit, onItalic: () -> Unit, onStrike: () -> Unit,
    onBullet: () -> Unit, onChecklist: () -> Unit, onDraw: () -> Unit, onImage: () -> Unit, onAttach: () -> Unit,
    recordingSince: Long? = null, onMic: () -> Unit = {},
    onPlace: () -> Unit = {}, locating: Boolean = false,
) {
    Surface(tonalElevation = 3.dp, modifier = Modifier.imePadding()) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            IconButton(onClick = onDraw) { Icon(Icons.Default.Draw, "Disegna", tint = MaterialTheme.colorScheme.primary) }
            RecordButton(recordingSince, onMic)
            IconButton(onClick = onPlace, enabled = !locating) { Icon(Icons.Default.AddLocationAlt, "Aggiungi posizione (mappa)") }
            IconButton(onClick = onChecklist) { Icon(Icons.Default.Checklist, "Checklist") }
            IconButton(onClick = onBullet) { Icon(Icons.AutoMirrored.Filled.FormatListBulleted, "Elenco puntato") }
            IconButton(onClick = onHeading) { Icon(Icons.Default.Title, "Titolo") }
            IconButton(onClick = onBold) { Icon(Icons.Default.FormatBold, "Grassetto") }
            IconButton(onClick = onItalic) { Icon(Icons.Default.FormatItalic, "Corsivo") }
            IconButton(onClick = onStrike) { Icon(Icons.Default.FormatStrikethrough, "Barrato") }
            IconButton(onClick = onImage) { Icon(Icons.Default.Image, "Immagine") }
            IconButton(onClick = onAttach) { Icon(Icons.Default.AttachFile, "Allega file") }
        }
    }
}

@Composable
private fun LockedNoteGate(
    modifier: Modifier,
    title: String,
    biometric: Boolean,
    onBiometric: () -> Unit,
    onPassword: (CharArray) -> Unit,
) {
    var askPassword by remember { mutableStateOf(!biometric) }
    var password by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { if (biometric) onBiometric() }
    Column(modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(Icons.Default.Lock, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text("Nota bloccata", color = MaterialTheme.colorScheme.outline)
        Spacer(Modifier.height(24.dp))
        if (biometric) Button(onClick = onBiometric) { Text("Sblocca con biometria") }
        TextButton(onClick = { askPassword = true }) { Text("Usa la master password") }
    }
    if (askPassword) {
        AlertDialog(
            onDismissRequest = { askPassword = false },
            title = { Text("Master password") },
            text = {
                OutlinedTextField(value = password, onValueChange = { password = it }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), label = { Text("Password") })
            },
            confirmButton = { Button(onClick = { onPassword(password.toCharArray()); password = ""; askPassword = false }) { Text("Sblocca") } },
            dismissButton = { OutlinedButton(onClick = { askPassword = false }) { Text("Annulla") } },
        )
    }
}


/** Avatar dei collaboratori attivi nella barra in alto. */
@Composable
private fun PresenceAvatars(presences: List<com.anxdroid.tombonotes.domain.Presence>) {
    if (presences.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 4.dp)) {
        presences.take(3).forEach { p ->
            Box(
                Modifier.padding(horizontal = 1.dp).size(28.dp).clip(androidx.compose.foundation.shape.CircleShape)
                    .background(androidx.compose.ui.graphics.Color(p.colorArgb)),
                contentAlignment = Alignment.Center,
            ) { Text(p.initials, color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.labelSmall) }
        }
    }
}

/** Etichetta "sta modificando qui" sopra la riga in cui si trova un collaboratore. */
@Composable
private fun PresenceLabel(p: com.anxdroid.tombonotes.domain.Presence) {
    val color = androidx.compose.ui.graphics.Color(p.colorArgb)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
        Box(Modifier.width(3.dp).height(16.dp).background(color))
        Surface(color = color, shape = RoundedCornerShape(topEnd = 6.dp, bottomEnd = 6.dp)) {
            Text(
                "✎ ${p.name.substringBefore('@')} · ${p.device}",
                color = androidx.compose.ui.graphics.Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}


/** Pulsante registra/ferma con timer. */
@Composable
private fun RecordButton(recordingSince: Long?, onClick: () -> Unit) {
    if (recordingSince == null) {
        IconButton(onClick = onClick) { Icon(Icons.Default.Mic, "Registra nota audio") }
        return
    }
    var elapsed by remember { mutableStateOf(0L) }
    LaunchedEffect(recordingSince) { while (true) { elapsed = (System.currentTimeMillis() - recordingSince) / 1000; kotlinx.coroutines.delay(500) } }
    TextButton(onClick = onClick) {
        Icon(Icons.Default.Stop, "Ferma registrazione", tint = androidx.compose.ui.graphics.Color(0xFFE53935))
        Text("%d:%02d".format(elapsed / 60, elapsed % 60), color = androidx.compose.ui.graphics.Color(0xFFE53935))
    }
}

/**
 * Nota audio nel testo: play/pausa, avanzamento e durata. L'audio cifrato viene decifrato solo in
 * memoria e passato a MediaPlayer tramite MediaDataSource (nessun file in chiaro).
 */
@Composable
private fun AudioBlock(audioId: String, vm: EditorViewModel, editable: Boolean, onDelete: () -> Unit) {
    var player by remember { mutableStateOf<android.media.MediaPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0) }
    var duration by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    DisposableEffect(audioId) { onDispose { player?.release(); player = null } }
    LaunchedEffect(playing) {
        while (playing) { player?.let { position = it.currentPosition }; kotlinx.coroutines.delay(200) }
    }

    fun toggle() {
        val p = player
        if (p != null) { if (p.isPlaying) { p.pause(); playing = false } else { p.start(); playing = true }; return }
        scope.launch {
            val bytes = vm.loadAudio(audioId) ?: run { error = "Audio non disponibile"; return@launch }
            runCatching {
                android.media.MediaPlayer().apply {
                    setDataSource(object : android.media.MediaDataSource() {
                        override fun readAt(pos: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                            if (pos >= bytes.size) return -1
                            val n = minOf(size, bytes.size - pos.toInt())
                            System.arraycopy(bytes, pos.toInt(), buffer, offset, n)
                            return n
                        }
                        override fun getSize() = bytes.size.toLong()
                        override fun close() = Unit
                    })
                    setOnCompletionListener { playing = false; position = 0 }
                    prepare()
                    duration = this.duration
                    start()
                }
            }.onSuccess { player = it; playing = true }.onFailure { error = "Riproduzione non riuscita" }
        }
    }

    var menu by remember { mutableStateOf(false) }
    Surface(tonalElevation = 2.dp, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
            IconButton(onClick = ::toggle) {
                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pausa" else "Riproduci")
            }
            if (error != null) Text(error!!, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            else {
                androidx.compose.material3.Slider(
                    value = if (duration > 0) position.toFloat() / duration else 0f,
                    onValueChange = { f -> player?.let { val t = (f * duration).toInt(); it.seekTo(t); position = t } },
                    modifier = Modifier.weight(1f),
                )
                Text("%d:%02d".format((if (playing || position > 0) position else duration) / 60000, ((if (playing || position > 0) position else duration) / 1000) % 60),
                    style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 6.dp))
            }
            if (editable) Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Opzioni audio") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Elimina nota audio") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                        onClick = { menu = false; player?.release(); player = null; onDelete() })
                }
            }
        }
    }
}
