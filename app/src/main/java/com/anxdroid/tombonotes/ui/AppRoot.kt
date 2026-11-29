package com.anxdroid.tombonotes.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.anxdroid.tombonotes.ui.common.LOCAL_NETWORK_PERMISSION
import com.anxdroid.tombonotes.ui.common.hasLocalNetworkPermission
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.anxdroid.tombonotes.core.session.VaultState
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.ui.auth.LoginScreen
import com.anxdroid.tombonotes.ui.auth.UnlockScreen
import com.anxdroid.tombonotes.ui.editor.EditorScreen
import com.anxdroid.tombonotes.ui.main.MainScreen
import kotlinx.serialization.Serializable

@Serializable
data object MainRoute

@Serializable
data class EditorRoute(
    val noteId: String? = null,
    /** Apre subito la tela di disegno (scorciatoie, Air command, tasto della S Pen). */
    val startDrawing: Boolean = false,
    /** Apre subito la tela sopra questa immagine della nota (screenshot appena catturato). */
    val annotateImageId: String? = null,
    val folderId: String? = null,
    val organizationId: String? = null,
    val collectionId: String? = null,
)

/**
 * Radice: lo stato del vault decide cosa mostrare. Al lock l'intero NavHost viene smontato,
 * quindi nessuna schermata con dati decifrati resta nel back stack.
 */
@Composable
fun AppRoot(session: VaultSession) {
    val state by session.state.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val requestLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    // Allo sblocco parte il sync: chiedi il permesso di rete locale se manca (Android 17+).
    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(state) {
        if (state == VaultState.Unlocked && !hasLocalNetworkPermission(context)) requestLocalNetwork.launch(LOCAL_NETWORK_PERMISSION)
        // Android 13+: permesso per le notifiche delle modifiche (chiesto una volta per avvio, se manca).
        else if (state == VaultState.Unlocked && android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }
    when (state) {
        VaultState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        VaultState.NoAccount -> LoginScreen()
        VaultState.Locked -> UnlockScreen()
        VaultState.Unlocked -> {
            UnlockedNavigation()
            com.anxdroid.tombonotes.ui.auth.BiometricOfferDialog()
        }
    }
}

@Composable
private fun UnlockedNavigation() {
    val nav = rememberNavController()
    // Azioni rapide (scorciatoie, "Tombo ✎ Disegno", Air command): eseguite appena il vault è sbloccato.
    val pending by com.anxdroid.tombonotes.core.LaunchActions.pending.collectAsState()
    LaunchedEffect(pending) {
        when (pending) {
            com.anxdroid.tombonotes.core.LaunchAction.NewDrawing -> { com.anxdroid.tombonotes.core.LaunchActions.consume(); nav.navigate(EditorRoute(startDrawing = true)) }
            com.anxdroid.tombonotes.core.LaunchAction.NewNote -> { com.anxdroid.tombonotes.core.LaunchActions.consume(); nav.navigate(EditorRoute()) }
            else -> Unit // Search: gestita dalla schermata principale
        }
    }
    // Apertura di una nota dal tocco su una notifica di modifica.
    val openNote by com.anxdroid.tombonotes.core.LaunchActions.openNote.collectAsState()
    LaunchedEffect(openNote) {
        com.anxdroid.tombonotes.core.LaunchActions.consumeOpenNote()?.let { nav.navigate(EditorRoute(noteId = it)) }
    }
    // Screenshot catturato: nuova nota con l'immagine e tela già aperta per scriverci sopra.
    val screenshot by com.anxdroid.tombonotes.core.capture.ScreenCapture.pending.collectAsState()
    val shareVm: com.anxdroid.tombonotes.ui.share.ShareTargetViewModel = androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel()
    LaunchedEffect(screenshot) {
        com.anxdroid.tombonotes.core.capture.ScreenCapture.consume()?.let { jpeg ->
            shareVm.importScreenshot(jpeg) { noteId, imageId -> nav.navigate(EditorRoute(noteId = noteId, annotateImageId = imageId)) }
        }
    }
    // Condivisione da altre app: chiede in quale nota salvare (nuova o esistente), poi la apre.
    val share by com.anxdroid.tombonotes.core.LaunchActions.share.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    share?.let { payload ->
        com.anxdroid.tombonotes.ui.share.ShareTargetDialog(payload, onImported = { noteId, msg ->
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
            nav.navigate(EditorRoute(noteId = noteId))
        })
    }
    NavHost(navController = nav, startDestination = MainRoute) {
        composable<MainRoute> {
            // Tasto della penna in hover (Air command disattivato): nuovo disegno dalla lista.
            LaunchedEffect(Unit) {
                com.anxdroid.tombonotes.core.ink.PenButtonEvents.hoverClicks.collect { nav.navigate(EditorRoute(startDrawing = true)) }
            }
            MainScreen(
                onOpenNote = { nav.navigate(EditorRoute(noteId = it)) },
                onNewNote = { folder, org, col -> nav.navigate(EditorRoute(folderId = folder, organizationId = org, collectionId = col)) },
            )
        }
        composable<EditorRoute> {
            EditorScreen(onClose = { nav.popBackStack(MainRoute, inclusive = false) })
        }
    }
}
