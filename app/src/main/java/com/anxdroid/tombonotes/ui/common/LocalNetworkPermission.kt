package com.anxdroid.tombonotes.ui.common

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * Android 17 (API 37) introduce la protezione della rete locale: senza ACCESS_LOCAL_NETWORK le
 * connessioni verso IP privati (il tipico Vaultwarden self-hosted) vanno in timeout senza errori.
 */
const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

/** Il permesso esiste solo da Android 17 (API 37): prima l'accesso alla LAN è libero. */
fun hasLocalNetworkPermission(context: Context) =
    android.os.Build.VERSION.SDK_INT < 37 ||
        ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED

/**
 * Restituisce una funzione che esegue [action] dopo aver chiesto (se serve) il permesso di rete
 * locale. L'azione parte comunque: se il server è pubblico il permesso non è necessario.
 */
@Composable
fun rememberWithLocalNetwork(): ((() -> Unit) -> Unit) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.invoke(); pending = null
    }
    return { action ->
        if (hasLocalNetworkPermission(context)) action()
        else { pending = action; launcher.launch(LOCAL_NETWORK_PERMISSION) }
    }
}
