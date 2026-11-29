package com.anxdroid.tombonotes.ui.auth

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anxdroid.tombonotes.core.security.BiometricVaultException
import com.anxdroid.tombonotes.data.repository.AuthRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class BiometricOfferViewModel @Inject constructor(private val auth: AuthRepository) : ViewModel() {
    val offer: StateFlow<Boolean> = auth.offerBiometric
    private val _result = MutableStateFlow<String?>(null)
    val result: StateFlow<String?> = _result.asStateFlow()

    fun enable(activity: FragmentActivity) = viewModelScope.launch {
        auth.enableBiometric(activity)
            .onSuccess { _result.value = "Sblocco con impronta attivato. Alla prossima apertura basterà il dito." }
            .onFailure { e -> if (e !is BiometricVaultException.UserCanceled) _result.value = e.message ?: "Impossibile attivare l'impronta" }
    }

    fun dismiss(forever: Boolean) = viewModelScope.launch { auth.dismissBiometricOffer(forever) }
    fun clearResult() { _result.value = null }
}

/** Proposta di sblocco con impronta, mostrata dopo un accesso con master password. */
@Composable
fun BiometricOfferDialog(vm: BiometricOfferViewModel = hiltViewModel()) {
    val offer by vm.offer.collectAsState()
    val result by vm.result.collectAsState()
    val activity = LocalActivity.current as? FragmentActivity
    if (offer && activity != null) {
        AlertDialog(
            onDismissRequest = { vm.dismiss(forever = false) },
            icon = { Icon(Icons.Default.Fingerprint, null) },
            title = { Text("Sbloccare con l'impronta?") },
            text = {
                Column {
                    Text("La chiave del vault viene protetta dal processore sicuro del telefono e si apre solo con la tua impronta.")
                    Text("La master password resta valida e servirà di nuovo se aggiungi un'altra impronta al telefono.")
                }
            },
            confirmButton = { Button(onClick = { vm.enable(activity) }) { Text("Attiva") } },
            dismissButton = {
                Column {
                    TextButton(onClick = { vm.dismiss(forever = false) }) { Text("Non ora") }
                    TextButton(onClick = { vm.dismiss(forever = true) }) { Text("Non chiedere più") }
                }
            },
        )
    }
    result?.let { msg ->
        AlertDialog(
            onDismissRequest = vm::clearResult,
            title = { Text("Impronta") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = vm::clearResult) { Text("OK") } },
        )
    }
}
