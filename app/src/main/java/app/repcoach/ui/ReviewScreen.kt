@file:OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.repcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.repcoach.AppViewModel
import app.repcoach.COACH_CHAT
import app.repcoach.Screen
import app.repcoach.UiState
import app.repcoach.core.Check
import app.repcoach.core.Critique
import app.repcoach.core.Progression
import app.repcoach.core.SetType
import app.repcoach.core.WorkoutReview

/** Quick reasons, tapped in rather than typed in the gym. */
private val quickReasons = listOf(
    "Short on time", "Equipment taken", "Grip gave out", "Lower back", "Joint pain",
    "Tired / slept badly", "Felt strong", "Planned easy day", "Tried something new",
)

/**
 * A critical review of one logged workout: what the rules found, the lifter's reasons for what they
 * did, and the coach's verdict, which can be run again after the reasons change.
 */
@Composable
fun ReviewScreen(state: UiState, vm: AppViewModel) {
    val workout = state.reviewWorkout ?: return
    val saved = state.notesFor(workout.id)
    val benchmark = remember(workout, state.workouts, state.plans, state.programme) {
        WorkoutReview.benchmark(workout, state.workouts, state.plans, state.programme)
    }
    val checks = remember(benchmark, workout, state.workouts) { WorkoutReview.checks(workout, state.workouts, benchmark, state.programme) }
    var overall by remember(workout.id) { mutableStateOf(saved?.overall ?: "") }
    val perExercise = remember(workout.id) { mutableStateMapOf<String, String>().apply { saved?.perExercise?.let { putAll(it) } } }
    val busy = state.reviewing == workout.id

    // Reasons are kept when leaving the screen, so nothing typed is lost.
    val latest by rememberUpdatedState(Triple(workout.id, overall, perExercise.toMap()))
    DisposableEffect(workout.id) { onDispose { vm.saveReasons(latest.first, latest.second, latest.third) } }
    fun save() = vm.saveReasons(workout.id, overall, perExercise.toMap())

    // Exercises the rules flagged come first: they're the ones that need a reason.
    val flagged = checks.filter { it.tone != Check.Tone.GOOD }.mapNotNull { it.exercise }.toSet()
    val exerciseOrder = workout.exercises.map { it.name }.sortedBy { if (it in flagged) 0 else 1 }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Workout review", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = { save(); vm.go(Screen.HOME) }) { Text("Back") }
        }
        val minutes = ((workout.endMillis - workout.startMillis) / 60_000).coerceAtLeast(0)
        Text("${workout.title} · ${formatDate(workout.startMillis)} · $minutes min", style = MaterialTheme.typography.titleSmall)
        Text("Judged against: ${benchmark.label}.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("What you did", style = MaterialTheme.typography.titleMedium)
                workout.exercises.forEach { ex ->
                    Text(ex.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                    Text(ex.sets.joinToString("   ") { s -> "${Progression.fmt(s.weightKg)}×${s.reps}" + if (s.type == SetType.WARMUP) "w" else "" }, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("What the numbers say", style = MaterialTheme.typography.titleMedium)
                if (checks.isEmpty()) Text("Nothing the rules flag.", style = MaterialTheme.typography.bodySmall)
                checks.sortedBy { it.tone.ordinal }.forEach { c ->
                    val (mark, colour) = when (c.tone) {
                        Check.Tone.GAP -> "✗" to MaterialTheme.colorScheme.error
                        Check.Tone.GOOD -> "✓" to MaterialTheme.colorScheme.primary
                        Check.Tone.NOTE -> "•" to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row { Text("$mark ", color = colour); Text(c.text, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }

        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Why you did what you did", style = MaterialTheme.typography.titleMedium)
                Text("The review weighs these. A good reason turns a gap into a sensible call; a weak one won't.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = overall, onValueChange = { overall = it },
                    label = { Text("The session overall") }, modifier = Modifier.fillMaxWidth(), minLines = 2,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    quickReasons.forEach { r ->
                        AssistChip(onClick = { overall = if (overall.isBlank()) r else "${overall.trimEnd().trimEnd('.')}. $r" }, label = { Text(r) })
                    }
                }
                exerciseOrder.forEach { name ->
                    OutlinedTextField(
                        value = perExercise[name] ?: "",
                        onValueChange = { perExercise[name] = it },
                        label = { Text((if (name in flagged) "✗ " else "") + name) },
                        placeholder = { Text("Why? (optional)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false,
                    )
                }
            }
        }

        val review = saved?.review
        val stale = review != null && review.reasonsKey != currentKey(overall, perExercise.toMap())
        Button(
            onClick = { save(); vm.runReview(workout.id) },
            enabled = !busy && state.reviewing == null,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (busy) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.size(8.dp)); Text("The coach is reviewing…") }
            else Text(when { review == null -> "Get the critical review"; stale -> "Review again with my reasons"; else -> "Review again" })
        }
        if (state.settings.apiKey.isBlank()) Text("No Claude key: you'll get the rules-only review. Add a key in Settings for one that weighs your reasons.", style = MaterialTheme.typography.bodySmall)

        review?.let { CritiqueCard(it, stale) }
        if (review != null) {
            OutlinedButton(
                onClick = { save(); vm.startQuestion(COACH_CHAT, "About the review of ${workout.title} on ${formatDate(workout.startMillis)}: ") },
                Modifier.fillMaxWidth(),
            ) { Text("Argue with the coach about this review") }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Mirrors WorkoutNotes.reasonsKey for unsaved edits, so the button can say the review is out of date. */
private fun currentKey(overall: String, perExercise: Map<String, String>): String =
    app.repcoach.core.WorkoutNotes("", overall.trim(), perExercise.mapValues { it.value.trim() }.filterValues { it.isNotBlank() }).reasonsKey

@Composable
private fun CritiqueCard(c: Critique, stale: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("The coach's review", style = MaterialTheme.typography.titleMedium)
            Text(
                "Written ${formatDate(c.madeMillis)} " + if (c.source == "claude") "by Claude" else "by the built-in rules",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary,
            )
            if (stale) Text("Your reasons changed since this was written. Run it again to have them weighed.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Text(c.verdict, fontWeight = FontWeight.SemiBold)
            Section("Gaps", c.gaps, MaterialTheme.colorScheme.error, "✗")
            Section("What worked", c.strengths, MaterialTheme.colorScheme.primary, "✓")
            if (c.nextSteps.isNotEmpty()) {
                HorizontalDivider()
                Text("Next time", style = MaterialTheme.typography.titleSmall)
                c.nextSteps.forEachIndexed { i, s -> Text("${i + 1}. $s", style = MaterialTheme.typography.bodyMedium) }
            }
            if (c.reasonsTaken.isNotBlank()) {
                HorizontalDivider()
                Text("Your reasons", style = MaterialTheme.typography.titleSmall)
                Text(c.reasonsTaken, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Section(title: String, items: List<String>, colour: Color, mark: String) {
    if (items.isEmpty()) return
    HorizontalDivider()
    Text(title, style = MaterialTheme.typography.titleSmall)
    items.forEach { Row { Text("$mark ", color = colour); Text(it, style = MaterialTheme.typography.bodyMedium) } }
}
