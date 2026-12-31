package com.avas.bedtime.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import kotlin.random.Random

/**
 * Grown-ups check shown after the settings gear has been held for a few seconds.
 * A young child can't read the question or type the answer; a parent can.
 */
@Composable
fun ParentGateDialog(
    onPassed: () -> Unit,
    onDismiss: () -> Unit
) {
    val a = remember { Random.nextInt(3, 10) }
    val b = remember { Random.nextInt(3, 10) }
    var answer by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }

    fun submit() {
        if (answer.trim().toIntOrNull() == a + b) {
            onPassed()
        } else {
            wrong = true
            answer = ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Grown-ups only") },
        text = {
            androidx.compose.foundation.layout.Column {
                Text("To open Settings, answer: what is $a + $b?")
                OutlinedTextField(
                    value = answer,
                    onValueChange = { typed ->
                        answer = typed.filter { it.isDigit() }.take(3)
                        wrong = false
                    },
                    singleLine = true,
                    isError = wrong,
                    label = { Text(if (wrong) "Not quite, try again" else "Answer") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }, enabled = answer.isNotBlank()) { Text("Open Settings") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
