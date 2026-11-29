package com.anxdroid.tombonotes.core.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.anxdroid.tombonotes.MainActivity
import com.anxdroid.tombonotes.R
import com.anxdroid.tombonotes.core.LaunchActions
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.repository.NotesRepository
import com.anxdroid.tombonotes.data.repository.RemoteChange
import com.anxdroid.tombonotes.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Nota attualmente aperta nell'editor: per lei non si notifica (l'utente vede già il merge). */
object OpenNoteTracker {
    @Volatile var noteId: String? = null
}

/**
 * Notifiche "nota modificata" quando la modifica arriva da un altro dispositivo dello stesso utente o da un
 * collaboratore (note condivise). Origine: canale push di Vaultwarden, quindi funziona mentre Tombo è attivo
 * (anche in background) e il vault è sbloccato. Più modifiche ravvicinate alla stessa nota = una notifica.
 */
@Singleton
class NoteChangeNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val notes: NotesRepository,
    private val store: AccountStore,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val counts = ConcurrentHashMap<String, Int>()

    fun start() {
        createChannel()
        scope.launch { notes.remoteChanges.collect(::onChange) }
    }

    private suspend fun onChange(c: RemoteChange) {
        if (!store.currentPrefs().changeNotifications) return
        val foreground = withContext(Dispatchers.Main) {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        if (foreground && OpenNoteTracker.noteId == c.noteId) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return

        val n = counts.merge(c.noteId, 1, Int::plus) ?: 1
        val who = if (c.shared) "da un collaboratore" else "su un altro tuo dispositivo"
        val what = when (c.kind) {
            RemoteChange.Kind.Created -> "Nuova nota creata $who"
            RemoteChange.Kind.Edited -> if (n > 1) "Modificata $who ($n modifiche)" else "Modificata $who"
            RemoteChange.Kind.Trashed -> "Spostata nel cestino $who"
            RemoteChange.Kind.Restored -> "Ripristinata dal cestino $who"
        }
        // Il titolo di una nota bloccata non compare nella notifica (schermata di blocco).
        val title = if (c.locked) "Nota bloccata" else c.title
        val open = Intent(context, MainActivity::class.java)
            .setAction(LaunchActions.ACTION_OPEN_NOTE)
            .putExtra(LaunchActions.EXTRA_NOTE_ID, c.noteId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(context, c.noteId.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_shortcut_note)
            .setContentTitle(title)
            .setContentText(what)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(n > 1)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setGroup(GROUP)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .build()
        @Suppress("MissingPermission") // verificato sopra
        NotificationManagerCompat.from(context).notify(c.noteId.hashCode(), notification)
    }

    /** Azzerato quando l'utente apre la nota. */
    fun clear(noteId: String) {
        counts.remove(noteId)
        NotificationManagerCompat.from(context).cancel(noteId.hashCode())
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val ch = NotificationChannel(CHANNEL, context.getString(R.string.notif_channel_changes), NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = "Note modificate su altri dispositivi o da collaboratori" }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    companion object {
        const val CHANNEL = "note_changes"
        const val GROUP = "tombo_note_changes"
    }
}
