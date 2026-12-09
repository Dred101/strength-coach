package app.repcoach.core

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * What the lifter says about one logged workout (why they did what they did) and the coach's
 * critical review of it. Kept per workout so the reasons can be edited and the review run again.
 */
@Serializable
data class WorkoutNotes(
    val workoutId: String,
    /** Why the session went the way it did, in the lifter's words. */
    val overall: String = "",
    /** Reasons for individual exercises, by exercise name. */
    val perExercise: Map<String, String> = emptyMap(),
    val review: Critique? = null,
) {
    /** The reasons as one fingerprint, to tell whether a review saw the current ones. */
    val reasonsKey: String get() = (listOf(overall.trim()) + perExercise.toSortedMap().map { "${it.key}=${it.value.trim()}" }).joinToString("|")

    val hasReasons: Boolean get() = overall.isNotBlank() || perExercise.values.any { it.isNotBlank() }

    /** True when the reasons were edited after the review was written. */
    val reviewIsStale: Boolean get() = review != null && review.reasonsKey != reasonsKey
}

/** A critical review: the gaps first, then what worked, then three steps for next time. */
@Serializable
data class Critique(
    /** One or two blunt sentences: how the session measured up. */
    val verdict: String,
    val gaps: List<String>,
    val strengths: List<String>,
    val nextSteps: List<String>,
    /** How the lifter's reasons changed the judgement; empty when they gave none. */
    val reasonsTaken: String = "",
    /** "claude" or "rules". */
    val source: String,
    val madeMillis: Long,
    /** [WorkoutNotes.reasonsKey] at the time, so an edit to the reasons shows the review is out of date. */
    val reasonsKey: String = "",
)

/** What a workout is judged against. */
data class Benchmark(
    /** Where the benchmark came from, in the lifter's words. */
    val label: String,
    val plan: SessionPlan,
    /** The saved recommendation it carried out, if any. */
    val savedPlanId: String? = null,
)

/** One thing the rules noticed about the workout. */
data class Check(val tone: Tone, val text: String, val exercise: String? = null) {
    enum class Tone { GAP, GOOD, NOTE }
}

/**
 * Judges the lifter's most recent (or any) logged workout against what the app recommended, their
 * own trend on each lift, and the rules the app follows. The rules do the counting; Claude writes the
 * critique from those facts plus the lifter's reasons.
 */
object WorkoutReview {
    private val day = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)
    private const val HOUR = 3_600_000L

    /**
     * The recommended workout this one carried out; otherwise Full Body A or B as the programme and
     * the history before it would have prescribed; otherwise the engine's targets for the exercises
     * the lifter chose.
     */
    fun benchmark(workout: Workout, all: List<Workout>, plans: List<SavedPlan>, programme: Programme?): Benchmark {
        PlanReview.match(plans, all).entries.firstOrNull { it.value.id == workout.id }?.let { (id, _) ->
            val saved = plans.first { it.id == id }
            return Benchmark("The workout the app recommended on ${date(saved.createdMillis)}: ${saved.plan.title}", saved.plan, id)
        }
        val before = Progression(all.filter { it.startMillis < workout.startMillis }, workout.startMillis)
        val dayKey = Planner.dayKey(workout.title)
        val programmeDay = dayKey?.let { programme?.day(it) }
        if (programmeDay != null) {
            val exercises = programmeDay.exercises.map { before.target(it.name, 7, it.sets).toPlanned() }
            return Benchmark("${programmeDay.title} as the programme prescribed it from your history", SessionPlan(programmeDay.title, "", exercises, "rules"))
        }
        val exercises = workout.exercises.filter { e -> e.sets.any { it.isWorking } }.map { before.target(it.name, 7, 3).toPlanned() }
        return Benchmark("No recommendation for this session, so each exercise is judged against the app's target for it", SessionPlan(workout.title, "", exercises, "rules"))
    }

    /** Everything the rules can say about the workout without knowing why. */
    fun checks(workout: Workout, all: List<Workout>, benchmark: Benchmark, programme: Programme?): List<Check> {
        val out = mutableListOf<Check>()
        val earlier = all.filter { it.startMillis < workout.startMillis }
        val before = Progression(earlier, workout.startMillis)
        val anchors = programme?.anchors.orEmpty()
        val fromRecommendation = benchmark.savedPlanId != null || Planner.dayKey(benchmark.plan.title) != null

        // Against the plan, exercise by exercise.
        for (c in PlanReview.compare(benchmark.plan, workout)) {
            val p = c.planned
            when {
                p != null && c.done.isEmpty() && fromRecommendation ->
                    out += Check(Check.Tone.GAP, "${c.name}: skipped" + if (c.name in anchors) ". It's a main lift, so this week's progression on it is lost." else ".", c.name)
                p == null && fromRecommendation ->
                    out += Check(Check.Tone.NOTE, "${c.name}: not in the plan, added (${c.doneText}).", c.name)
                p != null && c.done.isNotEmpty() -> {
                    val top = c.done.maxOf { it.weightKg }
                    val gaps = mutableListOf<String>()
                    if (c.done.size < p.sets) gaps += "${c.done.size} of ${p.sets} sets"
                    p.weightKg?.let { t -> if (t > 0 && top < t - 1.0) gaps += "top set ${Progression.fmt(top)} kg against ${Progression.fmt(t)} kg planned" }
                    val under = c.done.count { it.reps < p.repsMin && it.weightKg >= top - 0.01 }
                    if (under > 0) gaps += "$under set${if (under == 1) "" else "s"} below ${p.repsMin} reps"
                    if (gaps.isNotEmpty()) out += Check(Check.Tone.GAP, "${c.name}: ${gaps.joinToString(", ")} (planned ${c.planText}; did ${c.doneText}).", c.name)
                    else if (c.done.size > p.sets + 1) out += Check(Check.Tone.NOTE, "${c.name}: ${c.done.size - p.sets} sets more than planned; extra sets past the plan add fatigue faster than gains.", c.name)
                    else out += Check(Check.Tone.GOOD, "${c.name}: did what was planned or better (${c.doneText}).", c.name)
                }
            }
        }

        // Progress on each lift against its last session and its 8-week trend.
        for (ex in workout.exercises) {
            val working = ex.sets.filter { it.type == SetType.NORMAL || it.type == SetType.FAILURE }
            if (working.isEmpty() || working.maxOf { it.weightKg } <= 0.0) continue
            val last = before.exposures[ex.name]?.lastOrNull() ?: continue
            val best = working.maxOf { Progression.e1rm(it) }
            val change = (best - last.bestE1rm) / last.bestE1rm * 100
            val vs = "estimated 1RM ${best.toInt()} kg vs ${last.bestE1rm.toInt()} kg on ${date(last.startMillis)}"
            val trend = Progression(earlier + workout, workout.endMillis).trend(ex.name)
            val stalled = if (trend?.plateau == true) " Still no gain over 8 weeks." else ""
            when {
                change >= 1.0 -> out += Check(Check.Tone.GOOD, "${ex.name}: up %.1f%%, $vs.".format(Locale.UK, change) + stalled, ex.name)
                change <= -3.0 -> out += Check(Check.Tone.GAP, "${ex.name}: down %.1f%%, $vs.".format(Locale.UK, abs(change)) + stalled, ex.name)
                ex.name in anchors -> out += Check(Check.Tone.GAP, "${ex.name}: no progress on a main lift, $vs.$stalled", ex.name)
            }
        }

        // Effort: sets to failure on the heavy compounds.
        for (ex in workout.exercises) {
            val info = Exercises.info(ex.name)
            val failed = ex.sets.count { it.isWorking && (it.type == SetType.FAILURE || (it.rir != null && it.rir <= 0.5)) }
            if (failed > 0 && info.kind == Kind.COMPOUND) out += Check(Check.Tone.NOTE, "${ex.name}: $failed set${if (failed == 1) "" else "s"} to failure. On heavy compounds that adds recovery cost for no clear strength gain (Refalo 2023).", ex.name)
        }

        // Recovery: hard work on muscles that were still recovering when the session started.
        val tired = MuscleRecovery(earlier, workout.startMillis).recovering()
        val hitHard = workout.exercises.groupBy { Exercises.info(it.name).primary }
            .filterValues { list -> list.sumOf { e -> e.sets.count { it.isWorking } } >= 3 }.keys
        (tired intersect hitHard).takeIf { it.isNotEmpty() }?.let { m ->
            out += Check(Check.Tone.GAP, "Trained ${m.joinToString(", ") { it.label() }} hard while still recovering from the session before (under ${MuscleRecovery.READY_HOURS}–${MuscleRecovery.HEAVY_HOURS} h).")
        }

        // Weekly volume as of the end of this workout.
        val week = Progression(earlier + workout, workout.endMillis).weeklyVolume()
        val low = week.filterValues { it < Progression.WEEKLY_SET_TARGET / 2.0 }.keys
            .filter { it !in setOf(Muscle.CORE, Muscle.CALVES, Muscle.REAR_DELTS) }
        if (low.isNotEmpty()) out += Check(Check.Tone.NOTE, "Last 7 days: under ${Progression.WEEKLY_SET_TARGET / 2} hard sets for ${low.joinToString(", ") { it.label() }} (target ${Progression.WEEKLY_SET_TARGET}+ a week).")

        // Time.
        val minutes = ((workout.endMillis - workout.startMillis) / 60_000).toInt()
        benchmark.plan.estimatedMinutes?.let { est ->
            if (minutes > est * 1.25 && minutes - est >= 15) out += Check(Check.Tone.NOTE, "Took $minutes min against about $est planned.")
        }
        // Order: a main lift done after smaller work.
        val firstAnchor = workout.exercises.indexOfFirst { it.name in anchors }
        if (firstAnchor > 0 && workout.exercises.take(firstAnchor).any { Exercises.info(it.name).kind == Kind.ISOLATION }) {
            out += Check(Check.Tone.NOTE, "${workout.exercises[firstAnchor].name} came after isolation work; main lifts go first while you're fresh.", workout.exercises[firstAnchor].name)
        }
        return out
    }

    /** The briefing Claude reviews from: the workout, the benchmark, the rule checks, the reasons and the history. */
    fun briefing(workout: Workout, all: List<Workout>, benchmark: Benchmark, checks: List<Check>, notes: WorkoutNotes?, programme: Programme?, lifterNotes: String): String = buildString {
        val earlier = all.filter { it.startMillis < workout.startMillis }
        val before = Progression(earlier, workout.startMillis)
        val minutes = (workout.endMillis - workout.startMillis) / 60_000
        appendLine("## The workout to review: \"${workout.title}\" on ${date(workout.startMillis)}, $minutes min, ${workout.volumeKg().toInt()} kg total")
        workout.exercises.forEachIndexed { i, ex ->
            val sets = ex.sets.joinToString(", ") { s -> "${Progression.fmt(s.weightKg)}x${s.reps}" + when (s.type) { SetType.WARMUP -> " warm-up"; SetType.FAILURE -> " to failure"; SetType.DROPSET -> " drop"; else -> "" } + (s.rir?.let { " RIR ${Progression.fmt(it)}" } ?: "") }
            appendLine("${i + 1}. ${ex.name}: $sets" + if (ex.notes.isNotBlank()) " (Hevy note: ${ex.notes})" else "")
        }
        appendLine()
        appendLine("## Judged against: ${benchmark.label}")
        benchmark.plan.exercises.forEach { e ->
            appendLine("${e.name}: ${e.sets} x ${e.repsMin}-${e.repsMax} @ ${e.weightKg?.let { Progression.fmt(it) + " kg" } ?: "lifter's choice"}, ${e.targetRir} in reserve. ${e.reason}")
        }
        appendLine()
        appendLine("## What the app's rules found")
        checks.forEach { appendLine("- [${it.tone}] ${it.text}") }
        if (checks.isEmpty()) appendLine("Nothing stood out.")
        appendLine()
        appendLine("## Why the lifter did what they did")
        if (notes == null || !notes.hasReasons) appendLine("They gave no reasons.")
        else {
            if (notes.overall.isNotBlank()) appendLine("Overall: ${notes.overall.trim()}")
            notes.perExercise.filterValues { it.isNotBlank() }.forEach { (name, why) -> appendLine("$name: ${why.trim()}") }
        }
        if (lifterNotes.isNotBlank()) appendLine("Standing notes from the lifter: $lifterNotes")
        appendLine()
        appendLine("## Each lift's last sessions before this one")
        for (ex in workout.exercises) {
            val past = before.exposures[ex.name]?.takeLast(4) ?: continue
            appendLine("${ex.name}: " + past.joinToString("; ") { e -> "${date(e.startMillis)} " + e.workingSets.joinToString(", ") { "${Progression.fmt(it.weightKg)}x${it.reps}" } })
            before.trend(ex.name)?.let { t ->
                appendLine("  8-week trend before this session: best e1RM ${t.bestRecentE1rm.toInt()} kg" + (t.changePercent?.let { " (%+.1f%% on the 8 weeks before)".format(Locale.UK, it) } ?: "") + if (t.plateau) " PLATEAU" else "")
            }
        }
        appendLine()
        append(CoachContext.programmeText(programme, before))
        appendLine()
        appendLine("## Research behind the app's rules")
        listOf(Why.VOLUME, Why.FREQUENCY, Why.RECOVERY, Why.REPS, Why.RIR, Why.REST, Why.PROGRESSION, Why.DELOAD, Why.PLATEAU)
            .forEach { appendLine("- ${it.rule}: ${it.finding} (${it.source})") }
        // Recent context: what came before, so a deliberate easy day after a hard one reads as such.
        val lastWeek = earlier.filter { it.startMillis >= workout.startMillis - 7 * 24 * HOUR }
        appendLine()
        appendLine("## Sessions in the 7 days before")
        if (lastWeek.isEmpty()) appendLine("None.")
        lastWeek.forEach { w -> appendLine("${date(w.startMillis)}: ${w.title}, " + w.exercises.joinToString(", ") { "${it.name} ${it.sets.count { s -> s.isWorking }} sets" }) }
    }

    /** A review from the rules alone, for when there's no Claude key or Claude can't be reached. */
    fun rulesCritique(checks: List<Check>, notes: WorkoutNotes?, benchmark: Benchmark, now: Long = System.currentTimeMillis()): Critique {
        val gaps = checks.filter { it.tone == Check.Tone.GAP }
        val good = checks.filter { it.tone == Check.Tone.GOOD }
        val explained = notes?.perExercise?.filterValues { it.isNotBlank() }.orEmpty()
        fun withReason(c: Check) = c.text + (c.exercise?.let { explained[it] }?.let { " You said: \"${it.trim()}\"." } ?: "")
        val verdict = when {
            gaps.isEmpty() -> "Nothing the rules flag: you did the work and moved forward where it counted."
            gaps.size >= good.size -> "More fell short than went to plan: ${gaps.size} gap${if (gaps.size == 1) "" else "s"} against ${good.size} on target."
            else -> "Mostly on plan, with ${gaps.size} gap${if (gaps.size == 1) "" else "s"} to fix."
        }
        val next = buildList {
            gaps.firstOrNull { it.exercise != null }?.let { add("Fix ${it.exercise} first next time: hit the planned sets and weight before adding anything else.") }
            add("Follow the next recommended workout as written, main lifts first, and log every set in Hevy.")
            add(if (checks.any { it.text.startsWith("Last 7 days") }) "Top up the low-volume muscles in your next mixed session." else "Keep the weekly volume where it is and beat one number on each main lift.")
        }.take(3)
        return Critique(
            verdict = verdict,
            gaps = gaps.map(::withReason),
            strengths = good.map { it.text },
            nextSteps = next,
            reasonsTaken = if (notes?.hasReasons == true) "Rules-only review: your reasons are shown next to the gaps but not weighed. Add a Claude key in Settings for a review that weighs them." else "",
            source = "rules",
            madeMillis = now,
            reasonsKey = notes?.reasonsKey ?: WorkoutNotes("").reasonsKey,
        )
    }

    /** The latest review of a workout as text, for the general coach chat. */
    fun asText(workout: Workout, critique: Critique): String = buildString {
        appendLine("## The coach's last review: \"${workout.title}\" on ${date(workout.startMillis)}")
        appendLine(critique.verdict)
        critique.gaps.forEach { appendLine("- Gap: $it") }
        critique.strengths.forEach { appendLine("- Worked: $it") }
        critique.nextSteps.forEachIndexed { i, s -> appendLine("${i + 1}. $s") }
        if (critique.reasonsTaken.isNotBlank()) appendLine("Reasons: ${critique.reasonsTaken}")
    }

    private fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(day)
}
