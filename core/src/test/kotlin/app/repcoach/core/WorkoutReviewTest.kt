package app.repcoach.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkoutReviewTest {
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val t0 = 1_790_000_000_000L

    private val programme = Programme(
        days = listOf(
            ProgrammeDay("A", "Full Body A", listOf(
                ProgrammeExercise("Bench Press (Barbell)", 3, anchor = true),
                ProgrammeExercise("Squat (Barbell)", 3, anchor = true),
                ProgrammeExercise("Hammer Curl (Dumbbell)", 3, anchor = false),
            )),
        ),
        startMillis = t0 - 30 * day,
    )

    private fun workout(id: String, at: Long, title: String, vararg ex: Pair<String, List<LoggedSet>>) =
        Workout(id, title, at, at + hour, ex.map { ExerciseLog(it.first, it.second) }, source = "hevy")

    private val history = listOf(
        workout("a1", t0 - 7 * day, "Full Body A",
            "Bench Press (Barbell)" to List(3) { LoggedSet(80.0, 6) },
            "Squat (Barbell)" to List(3) { LoggedSet(100.0, 6) },
            "Hammer Curl (Dumbbell)" to List(3) { LoggedSet(16.0, 12) }),
    )

    @Test fun judgesFullBodyAgainstTheProgrammeFromEarlierHistory() {
        val last = workout("a2", t0, "Full Body A",
            "Bench Press (Barbell)" to List(3) { LoggedSet(80.0, 7) },
            "Hammer Curl (Dumbbell)" to List(3) { LoggedSet(16.0, 12) })
        val all = history + last
        val bench = WorkoutReview.benchmark(last, all, emptyList(), programme)
        assertTrue(bench.label.startsWith("Full Body A"))
        // The bench target comes from the session before, not from this one.
        assertEquals(80.0, bench.plan.exercises.first { it.name == "Bench Press (Barbell)" }.weightKg)

        val checks = WorkoutReview.checks(last, all, bench, programme)
        val squat = checks.first { it.exercise == "Squat (Barbell)" }
        assertEquals(Check.Tone.GAP, squat.tone)
        assertTrue("main lift" in squat.text)
        assertTrue(checks.any { it.exercise == "Bench Press (Barbell)" && it.tone == Check.Tone.GOOD && "up" in it.text })
    }

    @Test fun lighterThanPlannedIsAGapAndReasonsShowInTheRulesReview() {
        val last = workout("a2", t0, "Full Body A",
            "Bench Press (Barbell)" to List(3) { LoggedSet(70.0, 6) },
            "Squat (Barbell)" to List(3) { LoggedSet(100.0, 6) },
            "Hammer Curl (Dumbbell)" to List(3) { LoggedSet(16.0, 12) })
        val all = history + last
        val bench = WorkoutReview.benchmark(last, all, emptyList(), programme)
        val checks = WorkoutReview.checks(last, all, bench, programme)
        assertTrue(checks.any { it.exercise == "Bench Press (Barbell)" && it.tone == Check.Tone.GAP && "70 kg against 80 kg" in it.text })

        val notes = WorkoutNotes("a2", perExercise = mapOf("Bench Press (Barbell)" to "Shoulder niggle"))
        val critique = WorkoutReview.rulesCritique(checks, notes, bench, now = t0)
        assertTrue(critique.gaps.any { "Shoulder niggle" in it })
        assertEquals(3, critique.nextSteps.size)
        assertFalse(notes.copy(review = critique).reviewIsStale)
        assertTrue(notes.copy(review = critique, overall = "Slept badly").reviewIsStale)
    }

    @Test fun usesTheRecommendedWorkoutWhenOneMatches() {
        val plan = SessionPlan("Mixed session: back and arms", "", listOf(
            PlannedExercise("Lat Pulldown (Cable)", 3, 8, 12, 60.0, 2, 120),
        ), "claude")
        val saved = SavedPlan("p", t0 - hour, 7, 60, plan)
        val last = workout("m", t0, "Rep Coach: Mixed session: back and arms",
            "Lat Pulldown (Cable)" to List(2) { LoggedSet(60.0, 10) })
        val bench = WorkoutReview.benchmark(last, history + last, listOf(saved), programme)
        assertEquals("p", bench.savedPlanId)
        val checks = WorkoutReview.checks(last, history + last, bench, programme)
        assertNotNull(checks.firstOrNull { it.tone == Check.Tone.GAP && "2 of 3 sets" in it.text })
        val brief = WorkoutReview.briefing(last, history + last, bench, checks, WorkoutNotes("m", overall = "Gym closing"), programme, "")
        assertTrue("Overall: Gym closing" in brief)
        assertTrue("2 of 3 sets" in brief)
    }

    @Test fun flagsWorkOnStillRecoveringMuscles() {
        val yesterday = workout("y", t0 - 20 * hour, "Legs", "Squat (Barbell)" to List(6) { LoggedSet(100.0, 6) })
        val today = workout("t", t0, "Legs again", "Squat (Barbell)" to List(4) { LoggedSet(100.0, 6) })
        val all = history + yesterday + today
        val checks = WorkoutReview.checks(today, all, WorkoutReview.benchmark(today, all, emptyList(), programme), programme)
        assertTrue(checks.any { it.tone == Check.Tone.GAP && "quads" in it.text && "recovering" in it.text })
    }
}
