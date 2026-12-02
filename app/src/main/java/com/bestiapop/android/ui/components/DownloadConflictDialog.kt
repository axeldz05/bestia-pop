package com.bestiapop.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bestiapop.android.data.model.DownloadConflict

@Composable
fun DownloadConflictDialog(
    conflict: DownloadConflict,
    onOverwrite: (Boolean) -> Unit,
    onSaveAs: (String, Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    var showRename by remember(conflict.downloadId) { mutableStateOf(false) }
    var newTitle by remember(conflict.downloadId) {
        mutableStateOf("${conflict.existing.title} (2)")
    }
    var applyToRemaining by remember(conflict.downloadId) {
        mutableStateOf(conflict.applyToRemainingBatch)
    }

    if (showRename) {
        AlertDialog(
            onDismissRequest = onCancel,
            title = { Text("Nuevo título") },
            text = {
                Column {
                    Text("Se guardará como una canción nueva en la biblioteca.")
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = newTitle,
                        onValueChange = { newTitle = it },
                        label = { Text("Título") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (conflict.applyToRemainingBatch) {
                        Spacer(modifier = Modifier.height(8.dp))
                        BatchApplyCheckbox(
                            checked = applyToRemaining,
                            onCheckedChange = { applyToRemaining = it },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onSaveAs(newTitle, applyToRemaining) }) {
                    Text("Guardar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRename = false }) {
                    Text("Atrás")
                }
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Canción ya en la biblioteca") },
        text = {
            Column {
                Text(
                    "«${conflict.existing.title}» de ${conflict.existing.artist} ya está guardada." +
                        " ¿Querés sobrescribirla o crear una copia con otro título?",
                )
                if (conflict.applyToRemainingBatch) {
                    Spacer(modifier = Modifier.height(12.dp))
                    BatchApplyCheckbox(
                        checked = applyToRemaining,
                        onCheckedChange = { applyToRemaining = it },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onOverwrite(applyToRemaining) }) {
                Text("Sobrescribir")
            }
        },
        dismissButton = {
            Column {
                TextButton(onClick = { showRename = true }) {
                    Text("Crear nueva")
                }
                TextButton(onClick = onCancel) {
                    Text("Cancelar")
                }
            }
        },
    )
}

@Composable
private fun BatchApplyCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onCheckedChange(!checked) },
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text("Aplicar al resto del lote")
    }
}
