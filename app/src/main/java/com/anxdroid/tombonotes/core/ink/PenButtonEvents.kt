package com.anxdroid.tombonotes.core.ink

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Tocchi della S Pen con tasto laterale premuto, intercettati a livello di Activity.
 * Su Samsung arrivano come azioni proprietarie (211/212/213) che Compose non interpreta.
 */
object PenButtonEvents {
    const val SAMSUNG_PEN_DOWN = 211
    private val _taps = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val taps: SharedFlow<Unit> = _taps.asSharedFlow()
    fun emitTap() { _taps.tryEmit(Unit) }

    /**
     * Clic del tasto con la penna SOLLEVATA (hover). Arriva all'app solo se Air command di Samsung è
     * disattivato; altrimenti One UI lo intercetta a livello di sistema e apre il proprio menu.
     */
    private val _hoverClicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val hoverClicks: SharedFlow<Unit> = _hoverClicks.asSharedFlow()
    fun emitHoverClick() { _hoverClicks.tryEmit(Unit) }
}
