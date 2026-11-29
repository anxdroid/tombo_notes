package com.anxdroid.tombonotes.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.anxdroid.tombonotes.MainActivity
import com.anxdroid.tombonotes.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Azioni di avvio rapido (scorciatoie, Air command, icona "Tombo ✎ Disegno"). */
enum class LaunchAction { NewDrawing, NewNote, Search }

/** Contenuti condivisi verso Tombo da un'altra app (menu "Condividi" di Android). */
data class SharePayload(
    val uris: List<android.net.Uri>,
    val text: String?,
    val subject: String?,
) {
    val isEmpty get() = uris.isEmpty() && text.isNullOrBlank()
}

/**
 * Azione richiesta all'avvio, in attesa che il vault sia sbloccato: la navigazione la consuma
 * appena possibile (se il vault è bloccato prima si sblocca, poi si apre la tela).
 */
object LaunchActions {
    const val ACTION_NEW_DRAWING = "com.anxdroid.tombonotes.action.NEW_DRAWING"
    const val ACTION_NEW_NOTE = "com.anxdroid.tombonotes.action.NEW_NOTE"
    const val ACTION_SEARCH = "com.anxdroid.tombonotes.action.SEARCH"
    private const val DRAWING_ALIAS = "com.anxdroid.tombonotes.DrawingLauncher"

    const val ACTION_OPEN_NOTE = "com.anxdroid.tombonotes.action.OPEN_NOTE"
    const val EXTRA_NOTE_ID = "noteId"

    private val _pending = MutableStateFlow<LaunchAction?>(null)
    val pending: StateFlow<LaunchAction?> = _pending.asStateFlow()

    /** Condivisione in arrivo: resta in attesa finché il vault è sbloccato e l'utente sceglie la nota. */
    private val _share = MutableStateFlow<SharePayload?>(null)
    val share: StateFlow<SharePayload?> = _share.asStateFlow()
    fun consumeShare() { _share.value = null }

    /** Nota da aprire (tocco su una notifica di modifica). */
    private val _openNote = MutableStateFlow<String?>(null)
    val openNote: StateFlow<String?> = _openNote.asStateFlow()
    fun consumeOpenNote(): String? = _openNote.value.also { _openNote.value = null }

    fun handle(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                parseShare(intent)?.takeUnless { it.isEmpty }?.let { _share.value = it }
                return
            }
            ACTION_OPEN_NOTE -> { intent.getStringExtra(EXTRA_NOTE_ID)?.let { _openNote.value = it }; return }
        }
        _pending.value = when {
            intent.component?.className == DRAWING_ALIAS -> LaunchAction.NewDrawing
            intent.action == ACTION_NEW_DRAWING -> LaunchAction.NewDrawing
            intent.action == ACTION_NEW_NOTE -> LaunchAction.NewNote
            intent.action == ACTION_SEARCH -> LaunchAction.Search
            else -> return
        }
    }

    private fun parseShare(intent: Intent): SharePayload? {
        val uris = buildList {
            if (intent.action == Intent.ACTION_SEND) {
                androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java)?.let(::add)
            } else {
                androidx.core.content.IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java)?.let(::addAll)
            }
            intent.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { if (it !in this) add(it) } }
        }
        return SharePayload(uris, intent.getStringExtra(Intent.EXTRA_TEXT), intent.getStringExtra(Intent.EXTRA_SUBJECT))
    }

    fun request(action: LaunchAction) { _pending.value = action }
    fun consume(): LaunchAction? = _pending.value.also { _pending.value = null }

    /** Scorciatoie dinamiche (pressione lunga sull'icona; usano il package reale, anche in debug). */
    fun publishShortcuts(context: Context) {
        fun shortcut(id: String, label: String, action: String, icon: Int) = ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(label)
            .setIcon(IconCompat.createWithResource(context, icon))
            .setIntent(Intent(context, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            .build()
        ShortcutManagerCompat.setDynamicShortcuts(context, listOf(
            shortcut("new_drawing", "Nuovo disegno", ACTION_NEW_DRAWING, R.drawable.ic_shortcut_draw),
            shortcut("new_note", "Nuova nota", ACTION_NEW_NOTE, R.drawable.ic_shortcut_note),
            shortcut("search", "Cerca", ACTION_SEARCH, R.drawable.ic_shortcut_search),
            ShortcutInfoCompat.Builder(context, "screenshot")
                .setShortLabel("Screenshot")
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_screenshot))
                .setIntent(com.anxdroid.tombonotes.core.capture.ScreenCapture.intent(context).setAction(Intent.ACTION_VIEW))
                .build(),
        ))
    }

    fun isDrawingLauncherEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, DRAWING_ALIAS)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setDrawingLauncherEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, DRAWING_ALIAS),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }
}
