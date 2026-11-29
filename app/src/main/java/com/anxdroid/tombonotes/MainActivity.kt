package com.anxdroid.tombonotes

import android.os.Bundle
import android.view.MotionEvent
import com.anxdroid.tombonotes.core.ink.PenButtonEvents
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import com.anxdroid.tombonotes.core.session.VaultSession
import com.anxdroid.tombonotes.ui.AppRoot
import com.anxdroid.tombonotes.ui.theme.TomboNotesTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** FragmentActivity (non ComponentActivity) perché BiometricPrompt la richiede. */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject lateinit var session: VaultSession

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // S Pen con tasto premuto: azione Samsung 211, oppure DOWN con BUTTON_STYLUS_PRIMARY (altri produttori).
        val stylusButtonDown = ev.actionMasked == MotionEvent.ACTION_DOWN &&
            ev.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            (ev.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        if (ev.actionMasked == PenButtonEvents.SAMSUNG_PEN_DOWN || stylusButtonDown) PenButtonEvents.emitTap()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        logPen("generic", ev)
        if (isStylusButtonPress(ev)) { PenButtonEvents.emitHoverClick(); return true }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        com.anxdroid.tombonotes.core.LaunchActions.handle(intent)
    }

    private fun isStylusButtonPress(ev: MotionEvent) =
        ev.actionMasked == MotionEvent.ACTION_BUTTON_PRESS &&
            ev.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            (ev.actionButton == MotionEvent.BUTTON_STYLUS_PRIMARY || (ev.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0)

    private fun logPen(where: String, ev: MotionEvent) {
        if (BuildConfig.DEBUG && ev.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            ev.actionMasked != MotionEvent.ACTION_HOVER_MOVE) {
            android.util.Log.d("TomboPen", "$where action=${ev.actionMasked} buttons=${ev.buttonState} actionButton=${ev.actionButton}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.anxdroid.tombonotes.core.LaunchActions.handle(intent)
        com.anxdroid.tombonotes.core.LaunchActions.publishShortcuts(this)
        enableEdgeToEdge()
        setContent {
            TomboNotesTheme {
                AppRoot(session)
            }
        }
    }
}
