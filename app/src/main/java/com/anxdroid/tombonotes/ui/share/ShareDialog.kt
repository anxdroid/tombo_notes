package com.anxdroid.tombonotes.ui.share

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Business
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anxdroid.tombonotes.data.repository.MemberStatus
import com.anxdroid.tombonotes.data.repository.NotesRepository
import com.anxdroid.tombonotes.data.repository.OrgMember
import com.anxdroid.tombonotes.data.repository.ShareRepository
import com.anxdroid.tombonotes.data.repository.ShareUserResult
import com.anxdroid.tombonotes.domain.NoteCollection
import com.anxdroid.tombonotes.domain.NoteMarkup
import com.anxdroid.tombonotes.domain.Organization
import com.anxdroid.tombonotes.ui.common.TextInputDialog
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ShareState(
    val noteId: String = "",
    val noteOrgId: String? = null,
    val selectedOrgId: String? = null,
    val selectedCollections: Set<String> = emptySet(),
    val members: List<OrgMember> = emptyList(),
    val confirm: ShareUserResult.NeedsConfirmation? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class ShareViewModel @Inject constructor(
    private val notes: NotesRepository,
    private val share: ShareRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(ShareState())
    val state: StateFlow<ShareState> = _state.asStateFlow()
    val organizations: StateFlow<List<Organization>> = notes.organizations
    val collections: StateFlow<List<NoteCollection>> = notes.collections

    fun init(noteId: String) {
        if (_state.value.noteId == noteId) return
        val note = notes.note(noteId)
        _state.value = ShareState(
            noteId = noteId,
            noteOrgId = note?.organizationId,
            selectedOrgId = note?.organizationId ?: organizations.value.firstOrNull()?.id,
            selectedCollections = note?.collectionIds.orEmpty().toSet(),
        )
        loadMembers()
    }

    fun selectOrg(id: String) {
        if (_state.value.noteOrgId != null) return // una nota condivisa resta nella sua organizzazione
        _state.update { it.copy(selectedOrgId = id, selectedCollections = emptySet(), members = emptyList()) }
        loadMembers()
    }

    fun toggleCollection(id: String) = _state.update {
        it.copy(selectedCollections = if (id in it.selectedCollections) it.selectedCollections - id else it.selectedCollections + id)
    }

    fun createOrganization(name: String) = run("Organizzazione creata") {
        val id = share.createOrganization(name, "Note condivise")
        _state.update { it.copy(selectedOrgId = id) }
        loadMembers()
    }

    fun createCollection(path: String) = run("Collezione creata") {
        val org = _state.value.selectedOrgId ?: error("Seleziona un'organizzazione")
        val id = share.createCollection(org, path)
        _state.update { it.copy(selectedCollections = it.selectedCollections + id) }
    }

    fun applyCollections() = run("Nota condivisa") {
        val org = _state.value.selectedOrgId ?: error("Seleziona un'organizzazione")
        val cols = _state.value.selectedCollections.toList()
        require(cols.isNotEmpty()) { "Seleziona almeno una collezione" }
        notes.assignToCollections(_state.value.noteId, org, cols)
        _state.update { it.copy(noteOrgId = org) }
    }

    fun inviteUser(email: String, readOnly: Boolean) = run(null) {
        val org = _state.value.selectedOrgId ?: error("Seleziona un'organizzazione")
        val col = _state.value.selectedCollections.firstOrNull() ?: error("Seleziona o crea una collezione")
        // Prima la nota entra nella collezione, poi l'utente riceve accesso alla collezione.
        if (_state.value.noteOrgId == null) {
            notes.assignToCollections(_state.value.noteId, org, _state.value.selectedCollections.toList())
            _state.update { it.copy(noteOrgId = org) }
        }
        when (val r = share.shareCollectionWithUser(org, col, email, readOnly)) {
            ShareUserResult.Granted -> toast("$email ora ha accesso")
            ShareUserResult.Invited -> toast("Invito inviato a $email: confermalo quando l'avrà accettato")
            is ShareUserResult.NeedsConfirmation -> _state.update { it.copy(confirm = r) }
        }
        loadMembers()
    }

    fun askConfirm(member: OrgMember) = run(null) {
        _state.update { it.copy(confirm = ShareUserResult.NeedsConfirmation(member, share.fingerprintOf(member))) }
    }

    fun confirmMember() = run("Membro confermato") {
        val c = _state.value.confirm ?: return@run
        share.confirmMember(_state.value.selectedOrgId!!, c.member)
        _state.update { it.copy(confirm = null) }
        loadMembers()
    }

    fun dismissConfirm() = _state.update { it.copy(confirm = null) }

    fun plainTextForExport(): String? = notes.note(_state.value.noteId)?.let { n ->
        n.title + "\n\n" + NoteMarkup.preview(n.content, Int.MAX_VALUE)
    }

    private fun loadMembers() {
        val org = _state.value.selectedOrgId ?: return
        if (organizations.value.firstOrNull { it.id == org }?.canManage != true) return
        viewModelScope.launch {
            runCatching { share.members(org) }.onSuccess { m -> _state.update { it.copy(members = m) } }
        }
    }

    private fun toast(msg: String) = _state.update { it.copy(message = msg) }
    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun run(success: String?, block: suspend () -> Unit) = viewModelScope.launch {
        _state.update { it.copy(busy = true) }
        runCatching { block() }
            .onSuccess { success?.let(::toast) }
            .onFailure { e -> toast(e.message ?: "Operazione non riuscita (serve connessione)") }
        _state.update { it.copy(busy = false) }
    }
}

@Composable
fun ShareDialog(noteId: String, onDismiss: () -> Unit, vm: ShareViewModel = hiltViewModel(key = "share-$noteId")) {
    LaunchedEffect(noteId) { vm.init(noteId) }
    val state by vm.state.collectAsState()
    val orgs by vm.organizations.collectAsState()
    val allCollections by vm.collections.collectAsState()
    val context = LocalContext.current
    var newOrg by remember { mutableStateOf(false) }
    var newCollection by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var readOnly by remember { mutableStateOf(false) }

    val org = orgs.firstOrNull { it.id == state.selectedOrgId }
    val collections = allCollections.filter { it.organizationId == state.selectedOrgId }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Condividi nota") },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.message?.let {
                    Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                    LaunchedEffect(it) { kotlinx.coroutines.delay(4000); vm.consumeMessage() }
                }

                Text("Organizzazione", style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column {
                        orgs.forEach { o ->
                            FilterChip(
                                selected = o.id == state.selectedOrgId,
                                onClick = { vm.selectOrg(o.id) },
                                enabled = state.noteOrgId == null || state.noteOrgId == o.id,
                                label = { Text(o.name) },
                                leadingIcon = { Icon(Icons.Default.Business, null) },
                            )
                        }
                        if (state.noteOrgId == null) {
                            TextButton(onClick = { newOrg = true }) { Icon(Icons.Default.Add, null); Text("Nuova organizzazione") }
                        }
                    }
                }

                if (org != null) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("Collezioni", style = MaterialTheme.typography.titleSmall)
                    collections.forEach { c ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(enabled = !c.readOnly) { vm.toggleCollection(c.id) }) {
                            Checkbox(checked = c.id in state.selectedCollections, onCheckedChange = { vm.toggleCollection(c.id) }, enabled = !c.readOnly)
                            Text(c.path + if (c.readOnly) " (sola lettura)" else "")
                        }
                    }
                    if (org.canManage) TextButton(onClick = { newCollection = true }) { Icon(Icons.Default.Add, null); Text("Nuova collezione") }
                    Button(onClick = vm::applyCollections, enabled = !state.busy && state.selectedCollections.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.noteOrgId == null) "Sposta nella collezione" else "Aggiorna collezioni")
                    }

                    if (org.canManage) {
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        Text("Condividi con un utente", style = MaterialTheme.typography.titleSmall)
                        Text("L'utente riceve accesso alla collezione selezionata.", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(value = email, onValueChange = { email = it.trim() }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = readOnly, onCheckedChange = { readOnly = it })
                            Spacer(Modifier.width(8.dp)); Text("Sola lettura")
                        }
                        Button(onClick = { vm.inviteUser(email, readOnly); email = "" }, enabled = email.contains('@') && !state.busy, modifier = Modifier.fillMaxWidth()) {
                            Text("Invita / concedi accesso")
                        }
                        state.members.forEach { m ->
                            ListItem(
                                headlineContent = { Text(m.name ?: m.email) },
                                supportingContent = {
                                    Text(when (m.status) {
                                        MemberStatus.Invited -> "Invitato (in attesa di accettazione)"
                                        MemberStatus.Accepted -> "Da confermare"
                                        MemberStatus.Confirmed -> if (m.role <= 1) "Amministratore" else "Membro"
                                        MemberStatus.Revoked -> "Revocato"
                                    })
                                },
                                leadingContent = { Icon(Icons.Default.Person, null) },
                                trailingContent = {
                                    if (m.status == MemberStatus.Accepted) TextButton(onClick = { vm.askConfirm(m) }) { Text("Conferma") }
                                },
                            )
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Le note condivise restano nell'organizzazione: Bitwarden non permette di renderle di nuovo personali.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = {
                    vm.plainTextForExport()?.let { text ->
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                        context.startActivity(Intent.createChooser(send, "Invia copia non cifrata"))
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.AutoMirrored.Filled.Send, null); Spacer(Modifier.width(6.dp)); Text("Invia copia di testo (non cifrata)")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )

    if (newOrg) TextInputDialog("Nuova organizzazione", "Nome", confirm = "Crea",
        supporting = "Verrà creata sul tuo Vaultwarden con nuove chiavi RSA",
        onConfirm = { vm.createOrganization(it); newOrg = false }, onDismiss = { newOrg = false })
    if (newCollection) TextInputDialog("Nuova collezione", "Nome (usa / per le sottocollezioni)", confirm = "Crea",
        onConfirm = { vm.createCollection(it); newCollection = false }, onDismiss = { newCollection = false })

    state.confirm?.let { c ->
        AlertDialog(
            onDismissRequest = vm::dismissConfirm,
            title = { Text("Conferma ${c.member.email}") },
            text = {
                Column {
                    Text("Verifica con ${c.member.email} (di persona o al telefono) che la sua impronta sia:")
                    Spacer(Modifier.height(8.dp))
                    Text(c.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text("Confermando, la chiave dell'organizzazione viene cifrata con la sua chiave pubblica.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { Button(onClick = vm::confirmMember) { Text("Conferma") } },
            dismissButton = { TextButton(onClick = vm::dismissConfirm) { Text("Annulla") } },
        )
    }
}
