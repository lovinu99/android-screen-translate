package com.hdanh.gti.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Real state of the floating bubble, shared between [com.hdanh.gti.bubble.BubbleService]
 * and the UI. The service is the only writer, so the toggle always reflects whether the
 * bubble actually exists rather than what the user last tapped.
 */
object BubbleState {

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active

    fun setActive(value: Boolean) {
        _active.value = value
    }
}
