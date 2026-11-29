package com.anxdroid.tombonotes.ui.main

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Business
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.anxdroid.tombonotes.data.local.SortOrder
import com.anxdroid.tombonotes.data.local.ViewMode
import com.anxdroid.tombonotes.domain.Folder
import com.anxdroid.tombonotes.domain.Note
import com.anxdroid.tombonotes.domain.NoteCollection
import com.anxdroid.tombonotes.domain.NoteFilter
import com.anxdroid.tombonotes.domain.TreeNode
import com.anxdroid.tombonotes.ui.common.FolderPickerDialog
import com.anxdroid.tombonotes.ui.common.TextInputDialog
import com.anxdroid.tombonotes.ui.common.formatDate
import com.anxdroid.tombonotes.ui.drawing.InkPreview
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    onOpenNote: (String) -> Unit,
    onNewNote: (folderId: String?, organizationId: String?, collectionId: String?) -> Unit,
    vm: MainViewModel = hiltViewModel(),
) {
    val notes by vm.visibleNotes.collectAsState()
    val filter by vm.filter.collectAsState()
    val query by vm.query.collectAsState()
    val prefs by vm.prefs.collectAsState()
    val sync by vm.sync.collectAsState()
    val drawer by vm.drawer.collectAsState()
    val folders by vm.folders.collectAsState()
    val thumbs by vm.thumbs.collectAsState()
    val message by vm.message.collectAsState()
    val email by vm.email.collectAsState()

    val drawerState = rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var searching by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var newFolderParent by remember { mutableStateOf<String?>(null) }
    var folderAction by remember { mutableStateOf<Folder?>(null) }
    var moveNote by remember { mutableStateOf<Note?>(null) }

    LaunchedEffect(message) { message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }
    // Scorciatoia "Cerca"
    val launch by com.anxdroid.tombonotes.core.LaunchActions.pending.collectAsState()
    LaunchedEffect(launch) {
        if (launch == com.anxdroid.tombonotes.core.LaunchAction.Search) { com.anxdroid.tombonotes.core.LaunchActions.consume(); searching = true }
    }
    // Indietro: prima chiude il drawer, poi la ricerca; solo dopo esce dall'app.
    androidx.activity.compose.BackHandler(enabled = drawerState.isOpen || searching) {
        if (drawerState.isOpen) scope.launch { drawerState.close() } else { searching = false; vm.setQuery("") }
    }
    LaunchedEffect(sync.error) { sync.error?.let { snackbar.showSnackbar(it) } }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            NotesDrawer(
                data = drawer,
                email = email,
                selected = filter,
                onSelect = { vm.setFilter(it); scope.launch { drawerState.close() } },
                onNewFolder = { parent -> newFolderParent = parent ?: "" },
                onFolderLongPress = { folderAction = it },
                onSettings = { settings = true; scope.launch { drawerState.close() } },
            )
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = {
                        if (searching) {
                            TextField(
                                value = query, onValueChange = vm::setQuery, singleLine = true,
                                placeholder = { Text("Cerca nelle note") },
                                colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface, unfocusedContainerColor = MaterialTheme.colorScheme.surface),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Column {
                                Text(filterTitle(filter), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${notes.size} note", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) { Icon(Icons.Default.Menu, "Menu") }
                    },
                    actions = {
                        if (searching) {
                            IconButton(onClick = { searching = false; vm.setQuery("") }) { Icon(Icons.Default.Close, "Chiudi ricerca") }
                        } else {
                            IconButton(onClick = { searching = true }) { Icon(Icons.Default.Search, "Cerca") }
                        }
                        IconButton(onClick = { vm.setViewMode(if (prefs.viewMode == ViewMode.Grid) ViewMode.List else ViewMode.Grid) }) {
                            Icon(if (prefs.viewMode == ViewMode.Grid) Icons.Default.ViewAgenda else Icons.Default.GridView, "Cambia vista")
                        }
                        Box {
                            IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Ordina") }
                            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                                listOf(SortOrder.Modified to "Data modifica", SortOrder.Created to "Data creazione", SortOrder.Title to "Titolo").forEach { (s, label) ->
                                    DropdownMenuItem(text = { Text(label) }, leadingIcon = { RadioButton(selected = prefs.sortOrder == s, onClick = null) },
                                        onClick = { vm.setSort(s); sortMenu = false })
                                }
                                if (filter == NoteFilter.Trash) {
                                    HorizontalDivider()
                                    DropdownMenuItem(text = { Text("Svuota cestino") }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                                        onClick = { vm.emptyTrash(); sortMenu = false })
                                }
                            }
                        }
                    },
                )
            },
            floatingActionButton = {
                if (filter != NoteFilter.Trash) {
                    FloatingActionButton(onClick = {
                        when (val f = filter) {
                            is NoteFilter.InFolder -> onNewNote(f.folderId, null, null)
                            is NoteFilter.InCollection -> onNewNote(null, f.organizationId, f.collectionId)
                            else -> onNewNote(null, null, null)
                        }
                    }) { Icon(Icons.Default.Add, "Nuova nota") }
                }
            },
        ) { padding ->
            PullToRefreshBox(isRefreshing = sync.syncing, onRefresh = { vm.refresh() }, modifier = Modifier.padding(padding).fillMaxSize()) {
                if (notes.isEmpty()) {
                    EmptyState(if (query.isNotBlank()) "Nessun risultato" else if (filter == NoteFilter.Trash) "Il cestino è vuoto" else "Nessuna nota")
                } else if (prefs.viewMode == ViewMode.Grid) {
                    LazyVerticalStaggeredGrid(
                        // Colonne adattive: 2 su telefono, 3-4 su tablet (come Samsung Notes).
                        columns = StaggeredGridCells.Adaptive(minSize = 170.dp),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalItemSpacing = 10.dp,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(notes, key = { it.id }) { n ->
                            LaunchedEffect(n.id, n.modified, n.attachments) { vm.loadThumb(n) }
                            NoteCard(n, hidden = vm.isContentHidden(n), thumb = n.firstDrawingId?.let { thumbs[it]?.second }, grid = true,
                                onClick = { onOpenNote(n.id) }, menu = { NoteMenu(n, vm, onMove = { moveNote = n }, onDismiss = it) })
                        }
                    }
                } else {
                    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
                        items(notes, key = { it.id }) { n ->
                            NoteCard(n, hidden = vm.isContentHidden(n), thumb = null, grid = false,
                                onClick = { onOpenNote(n.id) }, menu = { NoteMenu(n, vm, onMove = { moveNote = n }, onDismiss = it) })
                        }
                    }
                }
            }
        }
    }

    newFolderParent?.let { parent ->
        TextInputDialog(
            title = if (parent.isEmpty()) "Nuova cartella" else "Nuova sottocartella in $parent",
            label = "Nome", supporting = "Usa / per creare sottocartelle", confirm = "Crea",
            onConfirm = { vm.createFolder(if (parent.isEmpty()) it else "$parent/$it"); newFolderParent = null },
            onDismiss = { newFolderParent = null },
        )
    }
    folderAction?.let { f -> FolderActionsDialog(f, vm, onNewSub = { newFolderParent = f.path; folderAction = null }, onDismiss = { folderAction = null }) }
    moveNote?.let { n -> FolderPickerDialog(folders, n.folderId, onPick = { vm.moveToFolder(n, it); moveNote = null }, onDismiss = { moveNote = null }) }
    if (settings) SettingsDialog(vm, prefs.autoLockMinutes, prefs.changeNotifications, onDismiss = { settings = false })
}

private fun filterTitle(f: NoteFilter) = when (f) {
    NoteFilter.All -> "Tutte le note"
    NoteFilter.Favorites -> "Preferiti"
    NoteFilter.Locked -> "Note bloccate"
    NoteFilter.Shared -> "Condivise"
    NoteFilter.Trash -> "Cestino"
    NoteFilter.Unfiled -> "Senza cartella"
    is NoteFilter.InFolder -> f.path.substringAfterLast('/')
    is NoteFilter.InCollection -> f.path.substringAfterLast('/')
}

@Composable
private fun EmptyState(text: String) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.AutoMirrored.Filled.Notes, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.outlineVariant)
        Text(text, color = MaterialTheme.colorScheme.outline)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NoteCard(
    n: Note,
    hidden: Boolean,
    thumb: com.anxdroid.tombonotes.core.ink.InkDocument?,
    grid: Boolean,
    onClick: () -> Unit,
    menu: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    Box {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = { showMenu = true }),
        ) {
            Column(Modifier.padding(14.dp)) {
                if (grid && !hidden && thumb != null) {
                    // clipToBounds: l'anteprima non deve mai uscire dal riquadro e coprire il titolo.
                    Box(Modifier.fillMaxWidth().heightIn(max = 220.dp).clipToBounds()) { InkPreview(thumb, maxHeightFraction = 1.2f) }
                    Spacer(Modifier.size(8.dp))
                }
                Text(n.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val preview = if (hidden) "Nota bloccata" else MainViewModel.previewOf(n)
                if (preview.isNotBlank()) {
                    Text(preview, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (grid) 8 else 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Text(formatDate(n.modified), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.weight(1f))
                    val icons = buildList<ImageVector> {
                        if (n.favorite) add(Icons.Default.Star)
                        if (n.locked) add(Icons.Default.Lock)
                        if (n.isShared) add(Icons.Default.Group)
                        if (n.hasDrawing) add(Icons.Default.Draw)
                        if (n.pendingSync) add(Icons.Default.CloudUpload)
                    }
                    icons.forEach { Icon(it, null, Modifier.size(14.dp).padding(start = 2.dp), tint = MaterialTheme.colorScheme.outline) }
                }
            }
        }
        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) { menu { showMenu = false } }
    }
}

@Composable
private fun NoteMenu(n: Note, vm: MainViewModel, onMove: () -> Unit, onDismiss: () -> Unit) {
    if (n.isTrashed) {
        DropdownMenuItem(text = { Text("Ripristina") }, onClick = { vm.restore(n); onDismiss() })
        DropdownMenuItem(text = { Text("Elimina definitivamente") }, onClick = { vm.deleteForever(n); onDismiss() })
    } else {
        DropdownMenuItem(text = { Text(if (n.favorite) "Rimuovi dai preferiti" else "Aggiungi ai preferiti") }, onClick = { vm.toggleFavorite(n); onDismiss() })
        DropdownMenuItem(text = { Text("Sposta in cartella") }, onClick = { onMove(); onDismiss() })
        DropdownMenuItem(text = { Text("Sposta nel cestino") }, onClick = { vm.trash(n); onDismiss() })
    }
}

@Composable
private fun NotesDrawer(
    data: DrawerData,
    email: String,
    selected: NoteFilter,
    onSelect: (NoteFilter) -> Unit,
    onNewFolder: (parent: String?) -> Unit,
    onFolderLongPress: (Folder) -> Unit,
    onSettings: () -> Unit,
) {
    ModalDrawerSheet(Modifier.width(320.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            Text("Tombo Notes", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(16.dp, 20.dp, 16.dp, 2.dp))
            Text(email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(horizontal = 16.dp))
            Spacer(Modifier.size(12.dp))
            DrawerEntry("Tutte le note", Icons.AutoMirrored.Filled.Notes, data.counts[NoteFilter.All], selected == NoteFilter.All) { onSelect(NoteFilter.All) }
            DrawerEntry("Preferiti", Icons.Default.Star, data.counts[NoteFilter.Favorites], selected == NoteFilter.Favorites) { onSelect(NoteFilter.Favorites) }
            DrawerEntry("Note bloccate", Icons.Default.Lock, data.counts[NoteFilter.Locked], selected == NoteFilter.Locked) { onSelect(NoteFilter.Locked) }
            DrawerEntry("Condivise", Icons.Default.Group, data.counts[NoteFilter.Shared], selected == NoteFilter.Shared) { onSelect(NoteFilter.Shared) }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Cartelle", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f).padding(start = 16.dp))
                IconButton(onClick = { onNewFolder(null) }) { Icon(Icons.Default.CreateNewFolder, "Nuova cartella") }
            }
            DrawerEntry("Senza cartella", Icons.Outlined.FolderOff, data.counts[NoteFilter.Unfiled], selected == NoteFilter.Unfiled) { onSelect(NoteFilter.Unfiled) }
            val expanded = remember { mutableStateMapOf<String, Boolean>() }
            data.folderTree.forEach { node ->
                FolderTreeItem(node, 0, expanded, selected, onSelect, onFolderLongPress)
            }

            data.collectionTrees.forEach { (org, tree) ->
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, bottom = 4.dp)) {
                    Icon(Icons.Default.Business, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text(org.name, style = MaterialTheme.typography.titleSmall)
                }
                tree.forEach { node -> CollectionTreeItem(node, 0, org.id, expanded, selected, onSelect) }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            DrawerEntry("Cestino", Icons.Default.Delete, data.counts[NoteFilter.Trash], selected == NoteFilter.Trash) { onSelect(NoteFilter.Trash) }
            DrawerEntry("Impostazioni", Icons.Default.Settings, null, false, onClick = onSettings)
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun DrawerEntry(label: String, icon: ImageVector, count: Int?, selected: Boolean, depth: Int = 0, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        icon = { Icon(icon, null) },
        badge = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                count?.let { Text("$it", style = MaterialTheme.typography.labelMedium) }
                trailing?.invoke()
            }
        },
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(start = (depth * 16).dp).heightIn(min = 48.dp),
    )
}

@Composable
private fun FolderTreeItem(
    node: TreeNode<Folder>, depth: Int, expanded: MutableMap<String, Boolean>,
    selected: NoteFilter, onSelect: (NoteFilter) -> Unit, onLongPress: (Folder) -> Unit,
) {
    val key = "f:${node.fullPath}"
    val isOpen = expanded[key] ?: false
    Box(Modifier.fillMaxWidth()) {
        DrawerEntry(
            label = node.segment, icon = Icons.Default.Folder, count = null, depth = depth,
            selected = (selected as? NoteFilter.InFolder)?.path == node.fullPath,
            trailing = if (node.children.isNotEmpty()) {
                { IconButton(onClick = { expanded[key] = !isOpen }, modifier = Modifier.size(32.dp)) { Icon(if (isOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, "Espandi") } }
            } else node.item?.let { f -> { IconButton(onClick = { onLongPress(f) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Settings, "Gestisci", Modifier.size(16.dp)) } } },
        ) { onSelect(NoteFilter.InFolder(node.fullPath, node.item?.id)) }
    }
    AnimatedVisibility(isOpen) {
        Column {
            node.item?.let { f ->
                Text("Gestisci cartella", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = ((depth + 1) * 16 + 24).dp, bottom = 4.dp).clickable { onLongPress(f) })
            }
            node.children.forEach { FolderTreeItem(it, depth + 1, expanded, selected, onSelect, onLongPress) }
        }
    }
}

@Composable
private fun CollectionTreeItem(
    node: TreeNode<NoteCollection>, depth: Int, orgId: String, expanded: MutableMap<String, Boolean>,
    selected: NoteFilter, onSelect: (NoteFilter) -> Unit,
) {
    val key = "c:$orgId:${node.fullPath}"
    val isOpen = expanded[key] ?: false
    val sel = selected as? NoteFilter.InCollection
    DrawerEntry(
        label = node.segment, icon = Icons.Default.FolderShared, count = null, depth = depth,
        selected = sel?.organizationId == orgId && sel.path == node.fullPath,
        trailing = if (node.children.isNotEmpty()) {
            { IconButton(onClick = { expanded[key] = !isOpen }, modifier = Modifier.size(32.dp)) { Icon(if (isOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, "Espandi") } }
        } else null,
    ) { onSelect(NoteFilter.InCollection(orgId, node.fullPath, node.item?.id)) }
    AnimatedVisibility(isOpen) {
        Column { node.children.forEach { CollectionTreeItem(it, depth + 1, orgId, expanded, selected, onSelect) } }
    }
}

@Composable
private fun FolderActionsDialog(f: Folder, vm: MainViewModel, onNewSub: () -> Unit, onDismiss: () -> Unit) {
    var rename by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(f.path) },
        text = {
            Column {
                ListItem(headlineContent = { Text("Nuova sottocartella") }, modifier = Modifier.clickable(onClick = onNewSub))
                ListItem(headlineContent = { Text("Rinomina / sposta") }, supportingContent = { Text("Anche le sottocartelle vengono aggiornate") }, modifier = Modifier.clickable { rename = true })
                ListItem(headlineContent = { Text("Elimina cartella") }, supportingContent = { Text("Le note restano, senza cartella") }, modifier = Modifier.clickable { confirmDelete = true })
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
    if (rename) TextInputDialog("Rinomina cartella", "Percorso completo", initial = f.path, confirm = "Salva",
        onConfirm = { vm.renameFolder(f, it); rename = false; onDismiss() }, onDismiss = { rename = false })
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Eliminare \"${f.name}\"?") },
        confirmButton = { TextButton(onClick = { vm.deleteFolder(f); confirmDelete = false; onDismiss() }) { Text("Elimina") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Annulla") } },
    )
}

@Composable
private fun SettingsDialog(vm: MainViewModel, autoLock: Int, changeNotifications: Boolean, onDismiss: () -> Unit) {
    val activity = androidx.activity.compose.LocalActivity.current as? FragmentActivity
    var bio by remember { mutableStateOf(vm.biometricEnrolled()) }
    var confirmLogout by remember { mutableStateOf(false) }
    val fingerprint = remember { vm.myFingerprint() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Impostazioni") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sblocco biometrico")
                        Text(if (vm.biometricAvailable()) "Impronta / volto (classe forte)" else "Non disponibile su questo dispositivo",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    Switch(checked = bio, enabled = vm.biometricAvailable(), onCheckedChange = { on ->
                        if (on) activity?.let { vm.enableBiometric(it); bio = true } else { vm.disableBiometric(); bio = false }
                    })
                }
                Spacer(Modifier.size(12.dp))
                val ctx = androidx.compose.ui.platform.LocalContext.current
                var drawingIcon by remember { mutableStateOf(com.anxdroid.tombonotes.core.LaunchActions.isDrawingLauncherEnabled(ctx)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Icona \"Tombo ✎ Disegno\"")
                        Text("Per Air command, Air actions e S Pen estratta: apre subito una tela nuova",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    Switch(checked = drawingIcon, onCheckedChange = {
                        com.anxdroid.tombonotes.core.LaunchActions.setDrawingLauncherEnabled(ctx, it); drawingIcon = it
                    })
                }
                Spacer(Modifier.size(12.dp))
                var shotIcon by remember { mutableStateOf(com.anxdroid.tombonotes.core.capture.ScreenCapture.isLauncherEnabled(ctx)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Icona \"Tombo 📷 Screenshot\"")
                        Text("Per Air command: cattura lo schermo e apre una nota per scriverci sopra. " +
                            "C'è anche il riquadro \"Screenshot in Tombo\" nelle Impostazioni rapide",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    Switch(checked = shotIcon, onCheckedChange = {
                        com.anxdroid.tombonotes.core.capture.ScreenCapture.setLauncherEnabled(ctx, it); shotIcon = it
                    })
                }
                Spacer(Modifier.size(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Notifiche delle modifiche")
                        Text("Note modificate su altri tuoi dispositivi o da collaboratori (con Tombo attivo e sbloccato)",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                    Switch(checked = changeNotifications, onCheckedChange = { vm.setChangeNotifications(it) })
                }
                Spacer(Modifier.size(12.dp))
                Text("Blocco automatico")
                listOf(0 to "Subito", 1 to "Dopo 1 minuto", 5 to "Dopo 5 minuti", 15 to "Dopo 15 minuti", -1 to "Mai").forEach { (m, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { vm.setAutoLock(m) }) {
                        RadioButton(selected = autoLock == m, onClick = { vm.setAutoLock(m) }); Text(label)
                    }
                }
                fingerprint?.let {
                    Spacer(Modifier.size(12.dp))
                    Text("La mia impronta (condivisione)")
                    Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.size(12.dp))
                TextButton(onClick = { vm.lock(); onDismiss() }) { Icon(Icons.Default.Lock, null); Spacer(Modifier.width(6.dp)); Text("Blocca ora") }
                TextButton(onClick = { confirmLogout = true }) { Icon(Icons.AutoMirrored.Filled.Logout, null); Spacer(Modifier.width(6.dp)); Text("Esci dall'account") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
    if (confirmLogout) AlertDialog(
        onDismissRequest = { confirmLogout = false },
        title = { Text("Uscire?") },
        text = { Text("La cache locale e le modifiche non sincronizzate verranno eliminate.") },
        confirmButton = { TextButton(onClick = { vm.logout(); confirmLogout = false; onDismiss() }) { Text("Esci") } },
        dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Annulla") } },
    )
}
