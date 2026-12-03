package app.repcoach.core

import kotlinx.serialization.Serializable

/**
 * The lifter's two fixed full-body days, done once each per week, built mostly on compound lifts.
 * The big lifts stay the same for a whole block so progressive overload is easy to track; any extra
 * gym days in between rotate exercises freely. Fixed and varied selection gave similar strength and
 * size gains when progression was tracked, variety helped motivation, and too much rotation can
 * blunt progress (Baz-Valle et al. 2019; Kassiano et al. 2022). See docs/RESEARCH.md.
 */
@Serializable
data class Programme(
    val days: List<ProgrammeDay>,
    /** When this block started; the anchors stay fixed for [BLOCK_WEEKS] weeks. */
    val startMillis: Long,
    /** Counts blocks, so a new block can rotate the accessories. */
    val block: Int = 1,
    /** Layout version, so a programme saved by an older build can be brought up to date. */
    val version: Int = 1,
    /** Exercises the lifter swapped for alternatives. They carry over into new blocks. */
    val swaps: List<Swap> = emptyList(),
) {
    /** Brings a programme saved by an older build up to the current layout without changing its lifts. */
    fun upgraded(): Programme {
        if (version >= VERSION) return this
        val days = days.map { d ->
            if (d.key != "A") d else {
                val bench = d.exercises.filter { it.anchor && "bench press" in it.name.lowercase() }
                d.copy(title = "Full Body A: Bench and squat", exercises = bench + (d.exercises - bench.toSet()))
            }
        }
        return copy(days = days, version = VERSION)
    }

    /** Compound lifts kept for the whole block. */
    val anchors: Set<String> get() = days.flatMap { d -> d.exercises.filter { it.anchor }.map { it.name } }.toSet()

    val allNames: Set<String> get() = days.flatMap { d -> d.exercises.map { it.name } }.toSet()

    fun day(key: String): ProgrammeDay? = days.firstOrNull { it.key == key }

    /** Grip or lower-back limits the lifter has flagged by swapping lifts out. */
    val limits: Set<SwapReason> get() = swaps.map { it.reason }.filter { it != SwapReason.VARIETY }.toSet()

    /** Lifts swapped out because of grip or the lower back: kept out of mixed sessions too. */
    val avoided: Set<String> get() = swaps.filter { it.reason != SwapReason.VARIETY }.map { it.from }.toSet()

    /** The swap that put [name] on [day], if it was swapped in. */
    fun swapFor(day: String, name: String): Swap? = swaps.firstOrNull { it.day == day && it.to == name }

    /**
     * Replaces [from] with [to] on [day], keeping its sets and its place, and whether it's a main lift.
     * Swapping an exercise that was itself swapped in still remembers the original.
     */
    fun swap(day: String, from: String, to: String, reason: SwapReason): Programme {
        val name = to.trim()
        val d = day(day) ?: return this
        if (name.isEmpty() || name == from || d.exercises.none { it.name == from }) return this
        val original = swapFor(day, from)?.from ?: from
        val others = swaps.filterNot { it.day == day && it.to == from }
        val newSwaps = if (name == original) others else others + Swap(day, original, name, reason)
        val newDays = days.map { x -> if (x.key != day) x else x.copy(exercises = x.exercises.map { e -> if (e.name == from) e.copy(name = name) else e }) }
        return copy(days = newDays, swaps = newSwaps)
    }

    /** Puts the original exercise back in place of [name] on [day]. */
    fun undoSwap(day: String, name: String): Programme {
        val s = swapFor(day, name) ?: return this
        return swap(day, name, s.from, s.reason)
    }

    /** Weeks since the block started, counting from 1. */
    fun week(now: Long): Int = ((now - startMillis) / WEEK).toInt() + 1

    companion object {
        const val BLOCK_WEEKS = 8
        const val MINUTES = 75
        const val VERSION = 2
        private const val WEEK = 7 * 24 * 3_600_000L

        /** Each slot lists the lifts that fit it, in order of preference. */
        private class Slot(val sets: Int, val anchor: Boolean, val options: List<String>)

        private val templates = listOf(
            // Bench goes first: lifts done first gain a little more strength (Nunes et al. 2021), and
            // bench is the lift this lifter most needs to move.
            Triple("A", "Bench and squat", listOf(
                Slot(4, true, listOf("Bench Press (Barbell)", "Bench Press (Dumbbell)")),
                Slot(4, true, listOf("Squat (Barbell)", "Leg Press (Machine)")),
                Slot(3, true, listOf("Romanian Deadlift (Barbell)")),
                Slot(3, false, listOf("Chest Supported Incline Row (Dumbbell)", "Seated Cable Row - V Grip (Cable)", "Single Arm Cable Row", "Seated Cable Row", "Dumbbell Row")),
                Slot(3, false, listOf("Single Arm Lateral Raise (Cable)", "Lateral Raise (Dumbbell)")),
                Slot(3, false, listOf("Hammer Curl (Dumbbell)", "Preacher Curl (Machine)", "Seated Incline Curl (Dumbbell)")),
            )),
            Triple("B", "Deadlift and overhead press", listOf(
                Slot(3, true, listOf("Deadlift (Barbell)")),
                Slot(3, true, listOf("Overhead Press (Barbell)", "Shoulder Press (Dumbbell)")),
                Slot(3, false, listOf("Lat Pulldown (Cable)", "Reverse Grip Lat Pulldown (Cable)", "Lat Pulldown (Machine)", "Pull Up")),
                Slot(3, false, listOf("Leg Press (Machine)", "Leg Press Horizontal (Machine)", "Bulgarian Split Squat")),
                Slot(3, false, listOf("Incline Bench Press (Smith Machine)", "Incline Bench Press (Dumbbell)")),
                Slot(3, false, listOf("Seated Leg Curl (Machine)", "Lying Leg Curl (Machine)", "Leg Curl (Machine)")),
                Slot(3, false, listOf("Triceps Pushdown", "Triceps Rope Pushdown", "Overhead Triceps Extension (Cable)")),
            )),
        )

        /**
         * Builds A and B from the lifts this lifter already does: in each slot, the first option they
         * have history with, otherwise the first option. A new block keeps the anchors and moves each
         * accessory on to the next option they know, for fresh angles without losing the big lifts.
         */
        fun design(p: Progression, previous: Programme? = null): Programme {
            val known = p.exerciseNames().toSet()
            val avoided = previous?.avoided.orEmpty()
            val block = (previous?.block ?: 0) + 1
            val days = templates.map { (key, focus, slots) ->
                val used = mutableSetOf<String>()
                val exercises = slots.mapNotNull { slot ->
                    val familiar = slot.options.filter { it in known && it !in used && (slot.anchor || it !in avoided) }
                    val prior = previous?.day(key)?.exercises?.firstOrNull { it.name in slot.options }?.name
                    val name = when {
                        slot.anchor && prior != null -> prior
                        !slot.anchor && prior != null && familiar.size > 1 -> familiar[(familiar.indexOf(prior) + 1).mod(familiar.size)]
                        else -> familiar.firstOrNull() ?: slot.options.firstOrNull { it !in used }
                    } ?: return@mapNotNull null
                    used += name
                    ProgrammeExercise(name, slot.sets, slot.anchor)
                }
                ProgrammeDay(key, "Full Body $key: $focus", exercises)
            }
            // Swaps carry over: the lifter swapped those lifts out for a reason, so a new block keeps them out.
            return (previous?.swaps.orEmpty()).fold(Programme(days, p.now, block, VERSION)) { prog, s -> prog.swap(s.day, s.from, s.to, s.reason) }
        }
    }
}

@Serializable
data class ProgrammeDay(val key: String, val title: String, val exercises: List<ProgrammeExercise>)

@Serializable
data class ProgrammeExercise(val name: String, val sets: Int, val anchor: Boolean)
