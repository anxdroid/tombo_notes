package com.anxdroid.tombonotes.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anxdroid.tombonotes.domain.Folder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val timeFmt = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val dateFmt = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

/** Oggi → ora; altrimenti data, come Samsung Notes. */
fun formatDate(instant: Instant): String {
    val zone = ZoneId.systemDefault()
    val dt = instant.atZone(zone)
    return if (dt.toLocalDate() == LocalDate.now(zone)) dt.format(timeFmt.withLocale(Locale.getDefault()))
    else dt.format(dateFmt.withLocale(Locale.getDefault()))
}

@Composable
fun FolderPickerDialog(folders: List<Folder>, current: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sposta in cartella") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                ListItem(
                    headlineContent = { Text("Nessuna cartella") },
                    leadingContent = { Icon(Icons.Outlined.FolderOff, null) },
                    trailingContent = { if (current == null) Icon(Icons.Default.Check, null) },
                    modifier = Modifier.clickable { onPick(null) },
                )
                folders.forEach { f ->
                    val depth = f.path.count { it == '/' }
                    ListItem(
                        headlineContent = { Text(f.name) },
                        supportingContent = f.parentPath?.let { { Text(it) } },
                        leadingContent = { Icon(Icons.Default.Folder, null) },
                        trailingContent = { if (current == f.id) Icon(Icons.Default.Check, null) },
                        modifier = Modifier.padding(start = (depth * 16).dp).clickable { onPick(f.id) },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
}

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initial: String = "",
    supporting: String? = null,
    confirm: String = "OK",
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value, onValueChange = { value = it }, label = { Text(label) }, singleLine = true,
                supportingText = supporting?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(value) }, enabled = value.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}
