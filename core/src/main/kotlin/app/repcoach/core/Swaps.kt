package app.repcoach.core

import kotlinx.serialization.Serializable

/** Why the lifter swapped an exercise out. Grip and lower-back swaps also steer what the coach suggests later. */
@Serializable
enum class SwapReason(val label: String) {
    GRIP("Grip gives out"),
    LOWER_BACK("Lower back"),
    VARIETY("Just for variety"),
}

/** One exercise swapped for another on a programme day. [from] is always the exercise the programme originally had. */
@Serializable
data class Swap(val day: String, val from: String, val to: String, val reason: SwapReason)

/** An alternative that works the same muscles, with how it treats the lower back and grip. */
data class SwapOption(
    val name: String,
    /** Little or no load on the lower back: the spine is supported or the weight isn't held on it. */
    val easyOnBack: Boolean,
    /** The weight isn't hanging from the hands, so grip can't be what ends the set. */
    val noGrip: Boolean,
    val note: String,
    /** The lifter has logged this exercise before, so progress tracks from day one. */
    val inHistory: Boolean = false,
)

/**
 * Alternatives for an exercise that hit the same muscles. Choosing a different exercise for the same
 * muscle keeps the gains: hip thrusts and back squats grew the glutes about equally (Plotkin et al.
 * 2023), and squat and leg press training gave similar strength and body composition changes (Rossi
 * et al. 2018). Names follow Hevy's spelling so history lines up. See docs/RESEARCH.md.
 */
object Swaps {
    private fun o(name: String, back: Boolean, grip: Boolean, note: String) = SwapOption(name, back, grip, note)

    private val legPress = o("Leg Press (Machine)", true, true, "Quads and glutes with your back supported by the pad.")
    private val legPressH = o("Leg Press Horizontal (Machine)", true, true, "Same as leg press, seated and a little lighter on the hips.")
    private val hack = o("Hack Squat (Machine)", true, true, "Squat pattern with the back on a pad: deep quad work, no bar on the spine.")
    private val belt = o("Belt Squat (Machine)", true, true, "Load hangs from the hips, so legs work hard while the spine stays unloaded.")
    private val bss = o("Bulgarian Split Squat", true, false, "One leg at a time, so much lighter loads. Hold dumbbells, or use the Smith machine if grip is the issue.")
    private val smithSquat = o("Squat (Smith Machine)", false, true, "Fixed bar path, feet forward; the bar still sits on your back, so lighter on it than a free squat but not unloaded.")
    private val goblet = o("Goblet Squat", true, false, "One dumbbell at the chest keeps you upright; good for lighter, higher-rep quad work.")
    private val legExt = o("Leg Extension (Machine)", true, true, "Isolates the quads with no back or grip involved.")
    private val lunge = o("Walking Lunge (Dumbbell)", true, false, "Quads and glutes one leg at a time; dumbbells test grip on long sets.")
    private val hipThrust = o("Hip Thrust (Barbell)", true, true, "Glutes and hamstrings with the upper back on a bench; the bar sits on your hips.")
    private val seatedCurl = o("Seated Leg Curl (Machine)", true, true, "Hamstrings at long lengths, which suits growth; nothing on the back or hands.")
    private val lyingCurl = o("Lying Leg Curl (Machine)", true, true, "Hamstrings with the body supported; no back or grip demand.")
    private val backExt = o("Back Extension (Weighted Hyperextension)", false, true, "Hamstrings and glutes through a hinge, hips on a pad. Uses the lower back lightly: start with bodyweight and stop if the warmth comes back.")
    private val ghr = o("Glute Ham Raise", true, true, "Hard hamstring work with the hips supported; bodyweight is plenty to start.")
    private val pullThrough = o("Cable Pull Through", true, false, "A light hinge where the cable pulls backwards, not down on the spine; good for learning to hinge from the hips.")
    private val dbRdl = o("Romanian Deadlift (Dumbbell)", false, false, "Same hinge with lighter loads; use straps if grip goes first.")
    private val trapBar = o("Deadlift (Trap bar)", false, false, "Handles at your sides keep you more upright, so less stress on the lower back than a straight bar. Use straps if grip goes first.")
    private val legPressHigh = o("Leg Press (Machine)", true, true, "Feet high on the platform shifts work to glutes and hamstrings with the back supported.")

    private val squatOptions = listOf(legPress, hack, belt, bss, legPressH, smithSquat, goblet, lunge, legExt)
    private val rdlOptions = listOf(seatedCurl, hipThrust, lyingCurl, ghr, backExt, pullThrough, dbRdl)
    private val deadliftOptions = listOf(hipThrust, trapBar, legPressHigh, backExt, seatedCurl, ghr, pullThrough)

    /** Barbell lifts that load the lower back heavily; avoided in mixed sessions once the lifter flags their back. */
    fun heavyOnBack(name: String): Boolean {
        val n = name.lowercase()
        val hinge = ("deadlift" in n || "romanian" in n || "good morning" in n) && "single leg" !in n
        val freeSquat = "squat" in n && listOf("split", "hack", "goblet", "belt", "machine", "pendulum").none { it in n }
        val bentRow = "bent over row" in n || "pendlay" in n
        return hinge || freeSquat || bentRow
    }

    /** Lifts where grip usually ends the set before the target muscles do. */
    fun gripLimited(name: String): Boolean {
        val n = name.lowercase()
        return ("deadlift" in n || "romanian" in n || "shrug" in n || "farmer" in n) && "straps" !in n
    }

    /** True when [name] works against the limits the lifter has flagged by swapping. */
    fun clashes(name: String, limits: Set<SwapReason>): Boolean =
        (SwapReason.LOWER_BACK in limits && heavyOnBack(name)) || (SwapReason.GRIP in limits && gripLimited(name))

    /**
     * Same-muscle alternatives for [exercise], best first for [reason]: back-friendly ones first when
     * the lower back is the problem, grip-free ones first for grip. [history] (most used first) adds
     * lifts the lifter already does for the same muscle; [exclude] drops lifts already in that day.
     */
    fun options(exercise: String, reason: SwapReason, history: List<String> = emptyList(), exclude: Set<String> = emptySet()): List<SwapOption> {
        val n = exercise.lowercase()
        val info = Exercises.info(exercise)
        val curated = when {
            "romanian" in n || "stiff leg" in n -> rdlOptions
            "deadlift" in n -> deadliftOptions
            "squat" in n || "leg press" in n -> squatOptions
            else -> emptyList()
        }
        val known = history.toSet()
        val fromHistory = history.filter { h ->
            val i = Exercises.info(h)
            i.primary == info.primary && curated.none { it.name == h } && !h.equals("Treadmill", true) && !h.equals("Walking", true)
        }.take(6).map { h -> SwapOption(h, !heavyOnBack(h), !gripLimited(h), "You've done this before for the same muscles.") }
        val library = if (curated.isEmpty()) Exercises.starterLibrary.filter { Exercises.info(it).primary == info.primary && it !in known }
            .map { o(it, !heavyOnBack(it), !gripLimited(it), "Works the same main muscle.") } else emptyList()
        val all = (curated + fromHistory + library)
            .distinctBy { it.name }
            .filter { it.name != exercise && it.name !in exclude }
            .map { it.copy(inHistory = it.name in known) }
        val score = { o: SwapOption ->
            when (reason) {
                SwapReason.LOWER_BACK -> (if (o.easyOnBack) 0 else 2) + (if (o.noGrip) 0 else 1)
                SwapReason.GRIP -> (if (o.noGrip) 0 else 2) + (if (o.easyOnBack) 0 else 1)
                SwapReason.VARIETY -> 0
            }
        }
        // Stable sort: within each band the curated order (closest match first) still holds.
        return all.sortedBy(score)
    }

    /** What to try before swapping, or alongside it, for each reason. */
    fun tip(reason: SwapReason): String = when (reason) {
        SwapReason.GRIP -> "If grip is the only problem, you can keep the lift and use lifting straps on the working sets: your legs and back still get the full work. Or pick a swap below that doesn't rely on grip."
        SwapReason.LOWER_BACK -> "These options take the load off your lower back while still working the same muscles. If the warmth lingers, spreads, or comes with pain, numbness or tingling, get it checked by a physio or GP."
        SwapReason.VARIETY -> "Changing exercise for the same muscle keeps the gains as long as you keep pushing the new one."
    }
}
