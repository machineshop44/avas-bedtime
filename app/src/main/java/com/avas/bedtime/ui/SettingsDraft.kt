package com.avas.bedtime.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Text shown in a settings field while typing. Once the user edits it, slower
 * echoes from storage are ignored so keystrokes are never dropped or reordered.
 */
internal class SettingsDraft(initial: String) {
    var text by mutableStateOf(initial)
        private set
    private var edited = false

    fun edit(value: String) {
        edited = true
        text = value
    }

    fun syncStored(stored: String) {
        if (!edited) text = stored
    }
}
