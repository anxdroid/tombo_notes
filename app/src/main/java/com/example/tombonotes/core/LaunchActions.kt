package com.example.tombonotes.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.example.tombonotes.MainActivity
import com.example.tombonotes.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Azioni di avvio rapido (scorciatoie, Air command, icona "Tombo ✎ Disegno"). */
enum class LaunchAction { NewDrawing, NewNote, Search }

/**
 * Azione richiesta all'avvio, in attesa che il vault sia sbloccato: la navigazione la consuma
 * appena possibile (se il vault è bloccato prima si sblocca, poi si apre la tela).
 */
object LaunchActions {
    const val ACTION_NEW_DRAWING = "com.example.tombonotes.action.NEW_DRAWING"
    const val ACTION_NEW_NOTE = "com.example.tombonotes.action.NEW_NOTE"
    const val ACTION_SEARCH = "com.example.tombonotes.action.SEARCH"
    private const val DRAWING_ALIAS = "com.example.tombonotes.DrawingLauncher"

    private val _pending = MutableStateFlow<LaunchAction?>(null)
    val pending: StateFlow<LaunchAction?> = _pending.asStateFlow()

    fun handle(intent: Intent?) {
        intent ?: return
        _pending.value = when {
            intent.component?.className == DRAWING_ALIAS -> LaunchAction.NewDrawing
            intent.action == ACTION_NEW_DRAWING -> LaunchAction.NewDrawing
            intent.action == ACTION_NEW_NOTE -> LaunchAction.NewNote
            intent.action == ACTION_SEARCH -> LaunchAction.Search
            else -> return
        }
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
