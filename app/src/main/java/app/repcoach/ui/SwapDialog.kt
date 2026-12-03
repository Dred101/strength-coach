@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package app.repcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.repcoach.core.Exercises
import app.repcoach.core.SwapReason
import app.repcoach.core.Swaps

/**
 * Picks a same-muscle alternative for one exercise on Full Body A or B. The reason reorders the list
 * (back-friendly or grip-free first) and is remembered, so the coach avoids similar lifts later.
 */
@Composable
fun SwapDialog(
    exercise: String,
    dayTitle: String,
    history: List<String>,
    inDay: Set<String>,
    onSwap: (String, SwapReason) -> Unit,
    onDismiss: () -> Unit,
) {
    var reason by remember { mutableStateOf(SwapReason.LOWER_BACK) }
    var custom by remember { mutableStateOf("") }
    val options = remember(exercise, reason, history, inDay) { Swaps.options(exercise, reason, history, inDay) }
    val muscle = remember(exercise) { Exercises.info(exercise).let { i -> (listOf(i.primary) + i.secondary).joinToString(", ") { it.name.lowercase().replace('_', ' ') } } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Swap $exercise", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                        TextButton(onClick = onDismiss) { Text("Cancel") }
                    }
                    Text(
                        "On ${dayTitle.substringBefore(":")}. Works: $muscle. The swap keeps the same sets and stays in your programme, including future blocks, until you undo it.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item {
                    Text("Why are you swapping it?", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SwapReason.entries.forEach { r -> FilterChip(selected = reason == r, onClick = { reason = r }, label = { Text(r.label) }) }
                    }
                    Text(Swaps.tip(reason), style = MaterialTheme.typography.bodySmall)
                }
                items(options, key = { it.name }) { o ->
                    Card(onClick = { onSwap(o.name, reason) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(o.name, fontWeight = FontWeight.SemiBold)
                            val tags = listOfNotNull(
                                "Easy on lower back".takeIf { o.easyOnBack },
                                "No grip limit".takeIf { o.noGrip },
                                "In your history".takeIf { o.inHistory },
                            )
                            if (tags.isNotEmpty()) Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            Text(o.note, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    Text("Or type the exercise exactly as it's named in Hevy, so your history lines up:", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = custom, onValueChange = { custom = it }, label = { Text("Exercise name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { onSwap(custom, reason) }, enabled = custom.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) { Text("Swap to this") }
                }
            }
        }
    }
}
