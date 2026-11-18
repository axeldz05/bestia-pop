package com.bestiapop.android.ui.screens.home

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Isolated search bar for [HomeScreen] that maintains its own internal text state
 * to prevent recomposition bottlenecks during rapid user typing.
 * Emits [onQueryChange] immediately for ultra-fast local library search,
 * while debouncing [onQueryDebounced] to avoid spamming the streaming catalog network.
 */
@Composable
fun HomeTopSearchBar(
    query: String,
    onQueryDebounced: (String) -> Unit,
    onActiveChanged: (Boolean) -> Unit,
    onSearchSubmit: (String) -> Unit,
    onClear: () -> Unit,
    onOpenHistory: () -> Unit,
    modifier: Modifier = Modifier,
    onQueryChange: ((String) -> Unit)? = null,
    localDebounceMs: Long = 160L,
    debounceMs: Long = 350L,
) {
    var internalText by rememberSaveable { mutableStateOf(query) }
    var lastReportedQuery by remember { mutableStateOf(query) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(query) {
        if (query != lastReportedQuery) {
            lastReportedQuery = query
            internalText = query
        }
    }

    LaunchedEffect(internalText) {
        val trimmed = internalText.trim()
        if (trimmed == lastReportedQuery) return@LaunchedEffect
        if (internalText.isBlank()) {
            lastReportedQuery = ""
            onQueryChange?.invoke("")
            onQueryDebounced("")
            return@LaunchedEffect
        }
        delay(localDebounceMs)
        lastReportedQuery = trimmed
        onQueryChange?.invoke(trimmed)
        delay((debounceMs - localDebounceMs).coerceAtLeast(0L))
        onQueryDebounced(trimmed)
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        OutlinedTextField(
            value = internalText,
            onValueChange = { newText ->
                internalText = newText
                if (newText.isEmpty()) {
                    lastReportedQuery = ""
                    onActiveChanged(false)
                    onQueryChange?.invoke("")
                    onQueryDebounced("")
                } else {
                    onActiveChanged(true)
                }
            },
            placeholder = { Text("Buscar…") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (internalText.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                internalText = ""
                                lastReportedQuery = ""
                                onQueryChange?.invoke("")
                                onActiveChanged(false)
                                onQueryDebounced("")
                                onClear()
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                            },
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Borrar")
                        }
                    }
                    IconButton(onClick = onOpenHistory) {
                        Icon(Icons.Default.History, contentDescription = "Historial")
                    }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions =
                KeyboardActions(
                    onSearch = {
                        val trimmed = internalText.trim()
                        lastReportedQuery = trimmed
                        onQueryChange?.invoke(trimmed)
                        onQueryDebounced(trimmed)
                        onSearchSubmit(trimmed)
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    },
                ),
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                ),
            modifier = Modifier.weight(1f),
        )
    }
}
