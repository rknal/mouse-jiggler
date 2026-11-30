package de.rknal.mousejiggler.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class JigglerStatus(
    val running: Boolean = false,
    val message: String = "Gestoppt",
    /** Sekunden bis zur nächsten Bewegung, null wenn nicht zutreffend. */
    val nextInSec: Int? = null,
    val moveCount: Int = 0,
    /** Sekunden bis zum automatischen Stopp, null wenn unbegrenzt. */
    val remainingSec: Int? = null,
)

/** Geteilter Zustand zwischen Service und UI. */
object JigglerState {
    private val _status = MutableStateFlow(JigglerStatus())
    val status: StateFlow<JigglerStatus> = _status.asStateFlow()

    fun update(block: (JigglerStatus) -> JigglerStatus) {
        _status.value = block(_status.value)
    }

    fun reset() {
        _status.value = JigglerStatus()
    }
}
