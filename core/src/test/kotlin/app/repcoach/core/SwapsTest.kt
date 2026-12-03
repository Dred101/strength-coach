package app.repcoach.core

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwapsTest {
    private val hour = 3_600_000L
    private val now = Instant.parse("2027-01-15T08:00:00Z").toEpochMilli()

    private fun workout(hoursAgo: Long, title: String, vararg exercises: String) = Workout(
        id = "w$hoursAgo", title = title, startMillis = now - hoursAgo * hour, endMillis = now - hoursAgo * hour + hour,
        exercises = exercises.map { ExerciseLog(it, List(3) { LoggedSet(60.0, 8, rir = 2.0) }) },
    )

    private val older = workout(24 * 30, "Old", "Squat (Barbell)", "Bench Press (Barbell)", "Deadlift (Barbell)", "Romanian Deadlift (Barbell)",
        "Seated Cable Row - V Grip (Cable)", "Lat Pulldown (Cable)", "Leg Press (Machine)", "Preacher Curl (Machine)", "Hip Thrust (Barbell)")
    private val p = Progression(listOf(older), now)

    @Test fun lowerBackOptionsPutBackFriendlyLiftsFirst() {
        val opts = Swaps.options("Squat (Barbell)", SwapReason.LOWER_BACK, p.exerciseNames())
        assertTrue(opts.isNotEmpty())
        assertTrue(opts.take(4).all { it.easyOnBack }, opts.take(4).toString())
        assertTrue(opts.none { it.name == "Squat (Barbell)" })
        assertTrue(opts.first { it.name == "Leg Press (Machine)" }.inHistory)
        // Every option still trains the same main muscle.
        assertTrue(opts.all { Exercises.info(it.name).primary == Muscle.QUADS }, opts.map { it.name }.toString())
    }

    @Test fun gripOptionsPutGripFreeLiftsFirst() {
        val opts = Swaps.options("Romanian Deadlift (Barbell)", SwapReason.GRIP)
        assertTrue(opts.take(4).all { it.noGrip })
        assertTrue(opts.any { it.name == "Hip Thrust (Barbell)" })
        assertTrue(opts.any { it.name == "Seated Leg Curl (Machine)" })
    }

    @Test fun swapKeepsSetsAndMainLiftAndCanBeUndone() {
        val prog = Programme.design(p)
        val swapped = prog.swap("A", "Romanian Deadlift (Barbell)", "Hip Thrust (Barbell)", SwapReason.LOWER_BACK)
        val e = swapped.day("A")!!.exercises.first { it.name == "Hip Thrust (Barbell)" }
        assertEquals(3, e.sets)
        assertTrue(e.anchor)
        assertEquals(setOf(SwapReason.LOWER_BACK), swapped.limits)
        assertEquals(setOf("Romanian Deadlift (Barbell)"), swapped.avoided)

        // Swapping again remembers the original lift.
        val again = swapped.swap("A", "Hip Thrust (Barbell)", "Seated Leg Curl (Machine)", SwapReason.LOWER_BACK)
        assertEquals("Romanian Deadlift (Barbell)", again.swapFor("A", "Seated Leg Curl (Machine)")!!.from)
        assertEquals(1, again.swaps.size)

        val undone = again.undoSwap("A", "Seated Leg Curl (Machine)")
        assertEquals(prog.day("A"), undone.day("A"))
        assertTrue(undone.swaps.isEmpty())
        assertNull(undone.swapFor("A", "Romanian Deadlift (Barbell)"))
    }

    @Test fun newBlockKeepsSwaps() {
        val swapped = Programme.design(p)
            .swap("A", "Squat (Barbell)", "Hack Squat (Machine)", SwapReason.LOWER_BACK)
            .swap("B", "Deadlift (Barbell)", "Hip Thrust (Barbell)", SwapReason.GRIP)
        val next = Programme.design(p, swapped)
        assertEquals(2, next.block)
        val a = next.day("A")!!.exercises.map { it.name }
        val b = next.day("B")!!.exercises.map { it.name }
        assertTrue("Hack Squat (Machine)" in a && "Squat (Barbell)" !in a, a.toString())
        assertTrue("Hip Thrust (Barbell)" in b && "Deadlift (Barbell)" !in b, b.toString())
        assertEquals(swapped.swaps.toSet(), next.swaps.toSet())
    }

    @Test fun mixedSessionsStayAwayFromFlaggedLifts() {
        val prog = Programme.design(p).swap("A", "Romanian Deadlift (Barbell)", "Seated Leg Curl (Machine)", SwapReason.LOWER_BACK)
        val a = workout(72, "Full Body A", "Bench Press (Barbell)", "Squat (Barbell)")
        val b = workout(50, "Full Body B", "Deadlift (Barbell)", "Overhead Press (Barbell)")
        val prog2 = Progression(listOf(older, workout(24 * 25, "Old 3", "Bent Over Row (Barbell)", "Good Morning (Barbell)", "Shrug (Barbell)"), a, b), now)
        val mixed = Planner(prog2, prog).plan(CheckIn(7, 90))
        assertEquals("Mixed session", mixed.title)
        assertTrue(mixed.exercises.none { Swaps.heavyOnBack(it.name) }, mixed.exercises.map { it.name }.toString())
    }

    @Test fun backAndGripFlags() {
        assertTrue(Swaps.heavyOnBack("Squat (Barbell)"))
        assertTrue(Swaps.heavyOnBack("Deadlift (Trap bar)"))
        assertFalse(Swaps.heavyOnBack("Hack Squat (Machine)"))
        assertFalse(Swaps.heavyOnBack("Bulgarian Split Squat"))
        assertTrue(Swaps.gripLimited("Shrug (Barbell)"))
        assertFalse(Swaps.gripLimited("Hip Thrust (Barbell)"))
    }

    @Test fun coachBriefingNamesSwapsAndLimits() {
        val prog = Programme.design(p).swap("A", "Romanian Deadlift (Barbell)", "Hip Thrust (Barbell)", SwapReason.LOWER_BACK)
        val text = CoachContext.programmeText(prog, p)
        assertTrue("Romanian Deadlift (Barbell) swapped for Hip Thrust (Barbell)" in text, text)
        assertTrue("Lower back" in text)
        assertFalse("Grip:" in text)
    }
}
