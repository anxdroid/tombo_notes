package com.example.tombonotes.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.example.tombonotes.ui.common.LOCAL_NETWORK_PERMISSION
import com.example.tombonotes.ui.common.hasLocalNetworkPermission
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.tombonotes.core.session.VaultState
import com.example.tombonotes.core.session.VaultSession
import com.example.tombonotes.ui.auth.LoginScreen
import com.example.tombonotes.ui.auth.UnlockScreen
import com.example.tombonotes.ui.editor.EditorScreen
import com.example.tombonotes.ui.main.MainScreen
import kotlinx.serialization.Serializable

@Serializable
data object MainRoute

@Serializable
data class EditorRoute(
    val noteId: String? = null,
    /** Apre subito la tela di disegno (scorciatoie, Air command, tasto della S Pen). */
    val startDrawing: Boolean = false,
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
    LaunchedEffect(state) {
        if (state == VaultState.Unlocked && !hasLocalNetworkPermission(context)) requestLocalNetwork.launch(LOCAL_NETWORK_PERMISSION)
    }
    when (state) {
        VaultState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        VaultState.NoAccount -> LoginScreen()
        VaultState.Locked -> UnlockScreen()
        VaultState.Unlocked -> {
            UnlockedNavigation()
            com.example.tombonotes.ui.auth.BiometricOfferDialog()
        }
    }
}

@Composable
private fun UnlockedNavigation() {
    val nav = rememberNavController()
    // Azioni rapide (scorciatoie, "Tombo ✎ Disegno", Air command): eseguite appena il vault è sbloccato.
    val pending by com.example.tombonotes.core.LaunchActions.pending.collectAsState()
    LaunchedEffect(pending) {
        when (pending) {
            com.example.tombonotes.core.LaunchAction.NewDrawing -> { com.example.tombonotes.core.LaunchActions.consume(); nav.navigate(EditorRoute(startDrawing = true)) }
            com.example.tombonotes.core.LaunchAction.NewNote -> { com.example.tombonotes.core.LaunchActions.consume(); nav.navigate(EditorRoute()) }
            else -> Unit // Search: gestita dalla schermata principale
        }
    }
    NavHost(navController = nav, startDestination = MainRoute) {
        composable<MainRoute> {
            // Tasto della penna in hover (Air command disattivato): nuovo disegno dalla lista.
            LaunchedEffect(Unit) {
                com.example.tombonotes.core.ink.PenButtonEvents.hoverClicks.collect { nav.navigate(EditorRoute(startDrawing = true)) }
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
