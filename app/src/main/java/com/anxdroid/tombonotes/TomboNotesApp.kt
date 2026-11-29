package com.anxdroid.tombonotes

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.anxdroid.tombonotes.data.local.AccountStore
import com.anxdroid.tombonotes.data.repository.AuthRepository
import com.anxdroid.tombonotes.data.repository.NotesRepository
import com.anxdroid.tombonotes.di.ApplicationScope
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class TomboNotesApp : Application() {
    @Inject lateinit var auth: AuthRepository
    @Inject lateinit var notes: NotesRepository
    @Inject lateinit var store: AccountStore
    @Inject lateinit var changeNotifier: com.anxdroid.tombonotes.core.notify.NoteChangeNotifier
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        appScope.launch { auth.initialize() }
        changeNotifier.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(AutoLockObserver())
    }

    /**
     * Blocco automatico: al ritorno in primo piano, se l'app è rimasta in background oltre il
     * timeout configurato, il vault viene bloccato (chiavi azzerate, DB chiuso).
     * Prima di andare in background vengono inviate le modifiche pendenti.
     */
    private inner class AutoLockObserver : DefaultLifecycleObserver {
        private var backgroundSince = 0L

        override fun onStop(owner: LifecycleOwner) {
            backgroundSince = System.currentTimeMillis()
            notes.schedulePush(0)
            appScope.launch {
                if (store.currentPrefs().autoLockMinutes == 0) {
                    kotlinx.coroutines.delay(1500) // lascia completare il push
                    auth.lock()
                }
            }
        }

        override fun onStart(owner: LifecycleOwner) {
            if (backgroundSince == 0L) return
            val elapsed = System.currentTimeMillis() - backgroundSince
            backgroundSince = 0L
            appScope.launch {
                val minutes = store.currentPrefs().autoLockMinutes
                if (minutes >= 0 && elapsed >= minutes * 60_000L) auth.lock()
                else notes.sync()
            }
        }
    }
}
