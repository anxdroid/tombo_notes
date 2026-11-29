package com.anxdroid.tombonotes.ui.auth

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.repository.AuthRepository
import com.anxdroid.tombonotes.data.repository.LoginResult
import com.anxdroid.tombonotes.data.repository.TwoFactorProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class LoginState(
    val server: String = "",
    val email: String = "",
    val caPem: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val twoFactor: List<Int>? = null,
)

@HiltViewModel
class LoginViewModel @Inject constructor(private val auth: AuthRepository) : ViewModel() {
    private val _state = MutableStateFlow(LoginState())
    val state: StateFlow<LoginState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val (server, email, ca) = auth.lastServerAndEmail()
            _state.update { it.copy(server = server.orEmpty(), email = email.orEmpty(), caPem = ca) }
        }
    }

    fun setServer(v: String) = _state.update { it.copy(server = v, error = null) }
    fun setEmail(v: String) = _state.update { it.copy(email = v, error = null) }
    fun setCa(pem: String?) = _state.update { it.copy(caPem = pem) }

    fun login(password: CharArray) = viewModelScope.launch {
        val s = _state.value
        _state.update { it.copy(busy = true, error = null) }
        handle(auth.login(s.server, s.email, password, s.caPem))
    }

    fun submitCode(code: String, provider: Int, remember: Boolean) = viewModelScope.launch {
        _state.update { it.copy(busy = true, error = null) }
        handle(auth.submitTwoFactor(code, provider, remember))
    }

    fun sendEmailCode() = viewModelScope.launch {
        auth.sendTwoFactorEmail().onFailure { e -> _state.update { it.copy(error = e.message) } }
    }

    fun cancelTwoFactor() {
        auth.cancelLogin()
        _state.update { it.copy(twoFactor = null, busy = false) }
    }

    private fun handle(r: LoginResult) = _state.update {
        when (r) {
            LoginResult.Success -> it.copy(busy = false, twoFactor = null)
            is LoginResult.TwoFactorRequired -> it.copy(busy = false, twoFactor = r.providers)
            is LoginResult.Error -> it.copy(busy = false, error = r.message)
        }
    }
}

@Composable
fun LoginScreen(vm: LoginViewModel = hiltViewModel()) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    val autofill = LocalAutofillManager.current
    val withLocalNetwork = com.anxdroid.tombonotes.ui.common.rememberWithLocalNetwork()
    val pickCa = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { context.contentResolver.openInputStream(it)?.use { s -> vm.setCa(s.readBytes().decodeToString()) } }
    }

    Scaffold { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(32.dp))
            Icon(Icons.Default.Lock, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
            Text("Tombo Notes", style = MaterialTheme.typography.headlineMedium)
            Text("Note cifrate end-to-end sul tuo Vaultwarden", color = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(24.dp))
            Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(state.server, vm::setServer, label = { Text("URL server") }, placeholder = { Text("https://vault.casa.lan") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(state.email, vm::setEmail, label = { Text("Email") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username + ContentType.EmailAddress })
                OutlinedTextField(
                    password, { password = it }, label = { Text("Master password") }, singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { IconButton(onClick = { showPassword = !showPassword }) { Icon(if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility, null) } },
                    modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { pickCa.launch(arrayOf("*/*")) }) { Text(if (state.caPem == null) "Importa CA (PEM)" else "CA importata ✓") }
                    if (state.caPem != null) TextButton(onClick = { vm.setCa(null) }) { Text("Rimuovi") }
                }
                Text("Necessaria solo se il server usa un certificato di una CA privata non installata nel sistema.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(
                    onClick = {
                        autofill?.commit() // propone al gestore di password (Google, Bitwarden, Samsung Pass) di salvare
                        val pw = password.toCharArray(); password = ""
                        withLocalNetwork { vm.login(pw) }
                    },
                    enabled = !state.busy && state.server.isNotBlank() && state.email.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Accedi")
                }
            }
        }
    }

    state.twoFactor?.let { providers -> TwoFactorDialog(providers, state.busy, state.error, vm) }
}

@Composable
private fun TwoFactorDialog(providers: List<Int>, busy: Boolean, error: String?, vm: LoginViewModel) {
    val supported = providers.filter { it == TwoFactorProvider.AUTHENTICATOR || it == TwoFactorProvider.EMAIL }
    var provider by remember { mutableStateOf(supported.firstOrNull() ?: -1) }
    var code by remember { mutableStateOf("") }
    var remember by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = vm::cancelTwoFactor,
        title = { Text("Verifica in due passaggi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (supported.isEmpty()) {
                    Text("Il tuo account richiede un metodo 2FA non supportato (es. WebAuthn/YubiKey). Abilita TOTP o email su Vaultwarden.")
                } else {
                    if (supported.size > 1) Row {
                        TextButton(onClick = { provider = TwoFactorProvider.AUTHENTICATOR }) { Text("App Authenticator") }
                        TextButton(onClick = { provider = TwoFactorProvider.EMAIL; vm.sendEmailCode() }) { Text("Email") }
                    }
                    Text(if (provider == TwoFactorProvider.EMAIL) "Inserisci il codice ricevuto via email" else "Inserisci il codice dell'app Authenticator")
                    if (provider == TwoFactorProvider.EMAIL) TextButton(onClick = vm::sendEmailCode) { Text("Invia di nuovo il codice") }
                    OutlinedTextField(code, { code = it }, singleLine = true, label = { Text("Codice") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(remember, { remember = it }); Text("Ricorda questo dispositivo")
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            Button(onClick = { vm.submitCode(code, provider, remember) }, enabled = !busy && code.isNotBlank() && provider >= 0) { Text("Verifica") }
        },
        dismissButton = { TextButton(onClick = vm::cancelTwoFactor) { Text("Annulla") } },
    )
}

// -------------------------------------------------------------------------------------------
// Sblocco
// -------------------------------------------------------------------------------------------

@HiltViewModel
class UnlockViewModel @Inject constructor(
    private val auth: AuthRepository,
    store: AccountStore,
) : ViewModel() {
    val email = store.account.map { it?.email.orEmpty() }
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val biometricEnabled = store.prefs.map { it.biometricEnabled }

    suspend fun shouldOfferBiometric() = biometricEnabled.first() && auth.isBiometricEnrolled()

    fun unlockWithPassword(password: CharArray) = viewModelScope.launch {
        _busy.value = true; _error.value = null
        auth.unlockWithPassword(password).onFailure { _error.value = it.message }
        _busy.value = false
    }

    fun unlockWithBiometric(activity: FragmentActivity) = viewModelScope.launch {
        _error.value = null
        auth.unlockWithBiometric(activity).onFailure { e ->
            if (e !is com.anxdroid.tombonotes.core.security.BiometricVaultException.UserCanceled) _error.value = e.message
        }
    }

    fun logout() = viewModelScope.launch { auth.logout() }
}

@Composable
fun UnlockScreen(vm: UnlockViewModel = hiltViewModel()) {
    val email by vm.email.collectAsState("")
    val busy by vm.busy.collectAsState()
    val error by vm.error.collectAsState()
    val activity = androidx.activity.compose.LocalActivity.current as? FragmentActivity
    var password by remember { mutableStateOf("") }
    var biometric by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        biometric = vm.shouldOfferBiometric()
        if (biometric && activity != null) vm.unlockWithBiometric(activity)
    }

    Scaffold { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(64.dp))
            Icon(Icons.Default.Lock, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
            Text("Vault bloccato", style = MaterialTheme.typography.headlineSmall)
            Text(email, color = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.height(24.dp))
            Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (biometric) {
                    Button(onClick = { activity?.let(vm::unlockWithBiometric) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Fingerprint, null); Spacer(Modifier.size(8.dp)); Text("Sblocca con biometria")
                    }
                }
                OutlinedTextField(password, { password = it }, label = { Text("Master password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedButton(onClick = { vm.unlockWithPassword(password.toCharArray()); password = "" },
                    enabled = !busy && password.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Sblocca")
                }
                TextButton(onClick = { confirmLogout = true }) { Text("Esci dall'account") }
            }
        }
    }
    if (confirmLogout) AlertDialog(
        onDismissRequest = { confirmLogout = false },
        title = { Text("Uscire?") },
        text = { Text("Verranno eliminate la cache locale e le modifiche non sincronizzate.") },
        confirmButton = { TextButton(onClick = { vm.logout(); confirmLogout = false }) { Text("Esci") } },
        dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Annulla") } },
    )
}
