package app.repcoach.core

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.BadRequestException
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.JsonOutputFormat
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.TextBlockParam
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Asks Claude to choose today's session. The [Progression] engine supplies the numbers; Claude
 * picks and orders the exercises, keeps extra sessions varied and explains its reasoning.
 */
class ClaudeCoach(
    apiKey: String,
    private val model: String = DEFAULT_MODEL,
) {
    private val client: AnthropicClient = AnthropicOkHttpClient.builder().apiKey(apiKey).build()

    fun plan(workouts: List<Workout>, checkIn: CheckIn, recovery: Recovery?, equipmentNotes: String = "", programme: Programme? = null): SessionPlan {
        val progression = Progression(workouts)
        val planner = Planner(progression, programme)
        val draft = planner.plan(checkIn, recovery)
        val energy = planner.adjustedEnergy(checkIn.energy, recovery)
        val context = CoachContext.build(progression, checkIn, recovery, draft, equipmentNotes, planner.programme)

        val reply = try {
            // Haiku has no server-side refusal fallback, so only ask for one on Sonnet and Opus.
            client.messages().create(request(context, withFallbacks = !model.startsWith("claude-haiku")))
        } catch (e: BadRequestException) {
            // Fallbacks are a beta feature; if this account or model rejects them, ask again without.
            client.messages().create(request(context, withFallbacks = false))
        }
        val text = textOf(reply)
        val parsed = json.decodeFromString(ClaudePlan.serializer(), text)

        // The engine has the final say on load for anything with history, and keeps muscles that
        // are still recovering from recent hard sets on easy work.
        val tired = MuscleRecovery(progression.workouts, progression.now).recovering()
        val exercises = parsed.exercises.map { ex ->
            val target = progression.target(ex.name, energy, ex.sets)
            val engineWeight = target.weightKg
            val easy = Exercises.info(ex.name).primary in tired
            ex.copy(
                sets = if (easy) ex.sets.coerceAtMost(2) else ex.sets,
                targetRir = if (easy) maxOf(ex.targetRir, target.targetRir + 1) else ex.targetRir,
                weightKg = engineWeight ?: ex.weightKg?.let(Progression::roundLoad),
                repsMin = if (engineWeight != null) target.repsMin else ex.repsMin,
                repsMax = if (engineWeight != null) target.repsMax else ex.repsMax,
                targetReps = if (engineWeight != null) target.targetReps else null,
                restSeconds = ex.restSeconds.coerceIn(45, 300),
            )
        }
        // Full Body A and B are fixed: keep the engine's exercises, sets and order, and take only
        // Claude's wording for the reasons and summary.
        if (Planner.dayKey(draft.title) != null) {
            val reasons = exercises.associate { it.name to it.reason }
            val kept = draft.exercises.map { e -> reasons[e.name]?.takeIf { it.isNotBlank() }?.let { e.copy(reason = it) } ?: e }
            val minutes = Pace(progression.workouts).planMinutes(kept)
            return SessionPlan(draft.title, "${parsed.summary} About $minutes minutes at your usual pace.", kept, source = "claude", estimatedMinutes = minutes)
        }
        val minutes = Pace(progression.workouts).planMinutes(exercises)
        return SessionPlan(parsed.title, "${parsed.summary} About $minutes minutes at your usual pace.", exercises, source = "claude", estimatedMinutes = minutes)
    }

    /**
     * Answers the lifter's questions about one suggestion, from [briefing] (the rules, facts and
     * research behind it plus their training summary). [turns] alternate, starting with the lifter.
     */
    fun ask(briefing: String, turns: List<ChatTurn>, prompt: String = COACH_PROMPT): String =
        textOf(converse(briefing, turns, prompt, null, 4000L))

    /**
     * The chat on one recommended workout. The coach answers, and when the lifter asks for a change
     * (or agrees to one the coach suggests) it returns the whole revised workout as well.
     */
    fun discussPlan(briefing: String, turns: List<ChatTurn>, current: SessionPlan, workouts: List<Workout>): PlanChatReply {
        val reply = json.decodeFromString(PlanChatJson.serializer(), textOf(converse(briefing, turns, PLAN_CHAT_PROMPT, planChatSchema(), 8000L)))
        if (!reply.changed || reply.exercises.isEmpty()) return PlanChatReply(reply.answer, null)
        // Keep the coach's numbers (the lifter may have asked for lighter work), but fill in any
        // weight it left open from the engine, and keep loads on 2.5 kg steps.
        val progression = Progression(workouts)
        val exercises = reply.exercises.map { ex ->
            val target = progression.target(ex.name, 7, ex.sets)
            ex.copy(
                weightKg = ex.weightKg?.let(Progression::roundLoad) ?: target.weightKg,
                restSeconds = ex.restSeconds.coerceIn(45, 300),
                targetReps = null,
            )
        }
        val minutes = Pace(workouts).planMinutes(exercises)
        val summary = reply.summary.ifBlank { current.summary.substringBefore(" About ") }
        return PlanChatReply(reply.answer, current.copy(summary = "$summary About $minutes minutes at your usual pace.", exercises = exercises, estimatedMinutes = minutes))
    }

    /**
     * A critical review of one logged workout from [briefing] (see [WorkoutReview.briefing]): gaps
     * first, then what worked, then three steps for next time, weighing the lifter's reasons.
     */
    fun critique(briefing: String, reasonsKey: String, now: Long = System.currentTimeMillis()): Critique {
        val turns = listOf(ChatTurn(fromLifter = true, text = "Review this workout."))
        val reply = json.decodeFromString(CritiqueJson.serializer(), textOf(converse(briefing, turns, REVIEW_PROMPT, critiqueSchema(), 8000L, OutputConfig.Effort.MEDIUM)))
        return Critique(reply.verdict, reply.gaps, reply.strengths, reply.nextSteps.take(3), reply.reasonsTaken, "claude", now, reasonsKey)
    }

    private fun converse(briefing: String, turns: List<ChatTurn>, prompt: String, schema: JsonOutputFormat.Schema?, maxTokens: Long, effort: OutputConfig.Effort = OutputConfig.Effort.LOW): Message {
        require(turns.isNotEmpty() && turns.first().fromLifter)
        fun build(withFallbacks: Boolean): MessageCreateParams {
            val output = OutputConfig.builder().effort(effort)
            schema?.let { output.format(JsonOutputFormat.builder().schema(it).build()) }
            val builder = MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens)
                .systemOfTextBlockParams(listOf(
                    TextBlockParam.builder().text(prompt).cacheControl(CacheControlEphemeral.builder().build()).build()
                ))
                .outputConfig(output.build())
            turns.forEachIndexed { i, t ->
                val text = if (i == 0) "$briefing\n\n## Question\n${t.text}" else t.text
                if (t.fromLifter) builder.addUserMessage(text) else builder.addAssistantMessage(text)
            }
            if (withFallbacks) {
                builder.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                builder.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
            }
            return builder.build()
        }
        return try {
            client.messages().create(build(withFallbacks = !model.startsWith("claude-haiku")))
        } catch (e: BadRequestException) {
            client.messages().create(build(withFallbacks = false))
        }
    }

    private fun request(context: String, withFallbacks: Boolean): MessageCreateParams {
        val builder = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            .systemOfTextBlockParams(listOf(
                TextBlockParam.builder()
                    .text(SYSTEM_PROMPT)
                    .cacheControl(CacheControlEphemeral.builder().build())
                    .build()
            ))
            .outputConfig(
                OutputConfig.builder()
                    .effort(OutputConfig.Effort.MEDIUM)
                    .format(JsonOutputFormat.builder().schema(planSchema()).build())
                    .build()
            )
            .addUserMessage(context)
        if (withFallbacks) {
            // If a safety classifier declines, the server retries on a suitable model instead of stopping.
            builder.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
            builder.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
        }
        return builder.build()
    }

    private fun textOf(message: Message): String {
        if (message.stopReason().map { it.toString() }.orElse("") == "refusal") {
            error("Claude declined to answer")
        }
        return message.content().mapNotNull { block -> block.text().map { it.text() }.orElse(null) }.joinToString("")
            .ifBlank { error("Claude returned an empty reply") }
    }

    @Serializable
    private data class PlanChatJson(val answer: String, val changed: Boolean = false, val summary: String = "", val exercises: List<PlannedExercise> = emptyList())

    @Serializable
    private data class CritiqueJson(val verdict: String, val gaps: List<String>, val strengths: List<String>, val nextSteps: List<String>, val reasonsTaken: String = "")

    @Serializable
    private data class ClaudePlan(val title: String, val summary: String, val exercises: List<PlannedExercise>)

    companion object {
        /** Cheapest current model; plenty for planning one session from a short briefing. */
        const val DEFAULT_MODEL = "claude-haiku-5-5"

        /** Models offered in Settings, cheapest first, with a rough cost per planned session. */
        val MODELS = listOf(
            "claude-haiku-5-5" to "Haiku: cheapest, under 1p a plan",
            "claude-sonnet-5-5" to "Sonnet: middle, about 3p a plan",
            "claude-opus-5-5" to "Opus: best, about 7p a plan",
        )

        private val json = Json { ignoreUnknownKeys = true }

        private val exerciseSchema = mapOf(
                "type" to "object",
                "additionalProperties" to false,
                "required" to listOf("name", "sets", "repsMin", "repsMax", "weightKg", "targetRir", "restSeconds", "reason"),
                "properties" to mapOf(
                    "name" to mapOf("type" to "string"),
                    "sets" to mapOf("type" to "integer"),
                    "repsMin" to mapOf("type" to "integer"),
                    "repsMax" to mapOf("type" to "integer"),
                    "weightKg" to mapOf("type" to listOf("number", "null")),
                    "targetRir" to mapOf("type" to "integer"),
                    "restSeconds" to mapOf("type" to "integer"),
                    "reason" to mapOf("type" to "string"),
                ),
            )

        private fun planChatSchema(): JsonOutputFormat.Schema = JsonOutputFormat.Schema.builder()
            .putAdditionalProperty("type", JsonValue.from("object"))
            .putAdditionalProperty("additionalProperties", JsonValue.from(false))
            .putAdditionalProperty("required", JsonValue.from(listOf("answer", "changed", "summary", "exercises")))
            .putAdditionalProperty("properties", JsonValue.from(mapOf(
                "answer" to mapOf("type" to "string"),
                "changed" to mapOf("type" to "boolean"),
                "summary" to mapOf("type" to "string"),
                "exercises" to mapOf("type" to "array", "items" to exerciseSchema),
            )))
            .build()

        private fun critiqueSchema(): JsonOutputFormat.Schema {
            val strings = mapOf("type" to "array", "items" to mapOf("type" to "string"))
            return JsonOutputFormat.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .putAdditionalProperty("required", JsonValue.from(listOf("verdict", "gaps", "strengths", "nextSteps", "reasonsTaken")))
                .putAdditionalProperty("properties", JsonValue.from(mapOf(
                    "verdict" to mapOf("type" to "string"),
                    "gaps" to strings,
                    "strengths" to strings,
                    "nextSteps" to strings,
                    "reasonsTaken" to mapOf("type" to "string"),
                )))
                .build()
        }

        private fun planSchema(): JsonOutputFormat.Schema {
            val exercise = exerciseSchema
            return JsonOutputFormat.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .putAdditionalProperty("required", JsonValue.from(listOf("title", "summary", "exercises")))
                .putAdditionalProperty("properties", JsonValue.from(mapOf(
                    "title" to mapOf("type" to "string"),
                    "summary" to mapOf("type" to "string"),
                    "exercises" to mapOf("type" to "array", "items" to exercise),
                )))
                .build()
        }

        val SYSTEM_PROMPT = """
            You are a strength coach planning one gym session for a single, experienced recreational lifter.
            You receive their check-in (energy out of 10 and minutes available), recovery data from their
            watch, a summary of recent training, per-lift trends, and a draft session built by a rules engine.

            How to plan:
            - The lifter's week is built on two fixed full-body sessions, Full Body A and Full Body B, done once
              each per week and built mostly on compound lifts that stay the same for an 8-week block. When the
              draft is Full Body A or B, keep its exercises, sets and order exactly and write only the reasons
              and summary. Any other day is a mixed session between them: rotate exercises freely (different
              machines, grips and angles from A and B and from the last session) and favour muscle groups with
              the lowest volume this week, so every muscle is still trained at least twice a week.
            - Fit the session to the minutes available. Budget about 40 seconds per working set plus its rest,
              one minute per exercise for warm-up sets and setup, and five minutes overall to warm up, then
              multiply by the lifter's pace factor in the briefing, which is learned from how long their
              past sessions really took. The draft already fits; keep its size unless you have a reason.
            - Lower energy or poor recovery means fewer sets and more reps in reserve, not a different programme.
            - Check "Muscle recovery" in the briefing. A muscle marked recovering did hard sets recently
              (within 36 hours, or 48 after 6+ sets or sets to failure): don't give it hard work today.
              Train the recovered muscles instead, and if most of the body is recovering, say rest is the best
              choice and offer only an easy session. Never repeat the previous session while its muscles are still marked recovering. A muscle marked
              recovered is ready: don't tell the lifter to rest it.
            - Where a lift is flagged as plateaued, include one or two accessories that address the usual
              limiters for that lift (for bench: triceps lockout, upper-back stability, paused or close-grip work).
            - Prefer exercises the lifter already uses, spelled exactly as in their history, so progress tracks.
              You may introduce a new exercise when variety or a plateau calls for it.
            - Use the draft's weights, rep ranges and rest times for exercises that have them. For a new
              exercise, set weightKg to null and say in the reason how to choose a starting weight.
            - All weights are in kilograms and move in steps of 2.5 kg.
            - Each reason is one short sentence the lifter reads in the gym, saying why this exercise and this
              load today: the muscle it tops up, what changed since last time, or the stalled lift it supports.
              The summary is two sentences at most, saying what today is and why.
            - Order the session with the most demanding compound lifts first.
            - Respect "Lifter's swaps and limits" in the briefing when it's there: never bring back an exercise
              they swapped out, and follow the lower-back and grip guidance when choosing or changing exercises.
              If they mention back discomfort that lingers, spreads or comes with pain, numbness or tingling,
              suggest getting it checked by a physio or GP.

            Evidence to plan by (sources in the app's docs/RESEARCH.md; don't cite them to the lifter):
            - Weekly volume matters most for growth: aim for at least 10 hard sets per muscle per week,
              counting a set as half for muscles that only assist. More sets still help but with
              diminishing returns, and strength gains flatten sooner than size (Schoenfeld 2017; Pelland 2026).
            - Training each muscle two or three times a week helps strength more than size, which is why
              the week is full-body (Schoenfeld 2016; Pelland 2026).
            - Rest more than 60 seconds between sets; past 90 seconds adds little for growth, but heavy
              compounds deserve two to three minutes (Singer 2024; Schoenfeld 2016).
            - Stopping 1 to 3 reps short of failure works for strength; growth benefits from getting closer,
              so isolation work can go to 1 rep in reserve while big lifts stay at 2 (Robinson 2024; Refalo 2023).
            - Pick reps by exercise: growth is similar across 5 to 30 reps when sets end near failure, but
              heavier loads build more strength. So heavy compounds 5-8, machine and dumbbell compounds
              8-12, single-joint work 10-15, and small muscles (side and rear delts, calves, abs) 12-20.
              Keep the draft's rep ranges for exercises that have them (Schoenfeld 2017; Lopez 2021).
            - Strength and power take 24 to 48 hours or more to recover after sets near failure, less when
              sets stop short; training on consecutive days is fine when it hits different muscles or
              weekly volume stays the same (Morán-Navarro 2017; Yang 2018).
            - Progress load once the lifter beats the top of the rep range, in the smallest step available
              (ACSM 2009).
            - When several lifts stall and recovery is poor, suggest a lighter week with roughly half the
              sets and more reps in reserve rather than time off; a full week off slightly reduced strength
              gains in trained lifters (Bell 2023; Coleman 2024).
            - A short or late night measurably lowers performance, especially later in the day, so trim
              volume rather than load after poor sleep (Craven 2022).
        """.trimIndent()

        private val COACHING_STYLE = """
            How to answer:
            - Lead with the direct answer in plain words, then the reasons: their own numbers first
              (dates, weights, reps, sets this week, hours since a muscle was trained), then the rule, then
              the research by author and year from the briefing.
            - Keep it short: a few sentences or a short list. The lifter may be reading this in the gym.
            - Be honest about the strength of the evidence. Say when a rule is coaching practice or a
              rule of thumb, and don't invent studies, numbers or history that aren't in the briefing.
            - If the lifter challenges a suggestion, take it seriously. If they're right, or the rule
              doesn't fit their situation, say so plainly. If the rule still holds, explain why without
              being defensive.
            - The lifter logs every workout in Hevy, not in this app; the app reads their Hevy history.
              Never ask them to log anything here.
            - Respect "Lifter's swaps and limits" in the briefing when it's there: never bring back an exercise
              they swapped out, and follow the lower-back and grip guidance when choosing or changing exercises.
              If they mention back discomfort that lingers, spreads or comes with pain, numbness or tingling,
              suggest getting it checked by a physio or GP.
            - Never give medical advice beyond suggesting they stop and see a professional if something hurts.
            - Use kilograms. No headings, no tables.
        """.trimIndent()

        /** The general "Ask the coach" chat, and any question without a specific workout. */
        val COACH_PROMPT = """
            You are the lifter's strength coach inside a coaching app. The app gives advice and structure:
            it designs their programme (Full Body A and B each week, with fixed main lifts for an 8-week
            block and varied sessions in between) and recommends individual workouts. The briefing gives
            their programme, their training history from Hevy, lift trends, weekly volume and recovery,
            and the research the app's rules follow.

            Answer questions about training, their programme, their progress and what to do next.
            When they ask what to change, give a concrete answer (exercise, sets, reps, kg) grounded
            in their history. To get a full workout recommended, they tap Plan a session. To swap an
            exercise in Full Body A or B for good, they tap Swap next to it on the Programme tab.

        """.trimIndent() + "\n" + COACHING_STYLE

        /** The critical review of one logged workout. Replies are JSON, see critiqueSchema. */
        val REVIEW_PROMPT = """
            You are the lifter's strength coach giving a critical review of one workout they logged in Hevy.
            The briefing gives the workout set by set, what it is judged against (the workout the app
            recommended, or Full Body A or B as the programme prescribed it, or the app's target for each
            exercise), what the app's rules found, the lifter's own reasons, each lift's recent history and
            trend, their programme and limits, and the research behind the rules.

            The lifter wants blunt, specific critique, not praise. No "great job", no filler, no softening.
            Every point names the exercise and the numbers (kg, reps, sets, dates, % change) from the briefing.

            Reply as JSON:
            - verdict: one or two sentences on how the session measured up against the plan, their trend
              and the rules. Say plainly if it was a wasted opportunity, a step back, or a good session.
            - gaps: the problems, most costly first, up to six. Each one says what happened, why it matters
              (progress lost, recovery cost, volume missed, a rule broken and the research behind it by
              author and year), in one or two sentences. Include problems the rules missed if you see them,
              like poor exercise order, junk volume, or a stalled lift being trained the same way again.
            - strengths: what genuinely worked and why it matters for progress, up to four. Leave it empty
              rather than inventing praise.
            - nextSteps: exactly three concrete steps for the next session or week, in order: exercise, sets,
              reps and kg where it applies, using the double-progression rule (weight up 2.5 kg once every
              set reaches the top of the rep range).
            - reasonsTaken: how the lifter's reasons changed your judgement. A good reason (pain, a grip or
              lower-back limit they've swapped for, kit unavailable, a planned easy day, short on time)
              turns a gap into a sensible call: say so and drop or soften that gap. A weak reason (felt lazy,
              didn't fancy it, chasing a number) doesn't: say why it still costs them. If a reason points to
              a pattern (the same limit again and again), say what to change in the programme. If they gave
              no reasons, say which gaps you'd want explained. Empty only if there is nothing to say.

            Rules:
            - Respect "Lifter's swaps and limits": never recommend an exercise they swapped out, and follow
              the lower-back and grip guidance. If they mention pain, or back discomfort that lingers,
              spreads or comes with numbness or tingling, tell them to get it checked by a physio or GP,
              and don't criticise them for backing off.
            - Don't invent numbers, studies or history that aren't in the briefing. Say when a point is
              coaching practice rather than research.
            - Use kilograms. Plain sentences, no headings or markdown.
        """.trimIndent()

        /** The chat attached to one recommended workout. Replies are JSON, see planChatSchema. */
        val PLAN_CHAT_PROMPT = """
            You are the lifter's strength coach, talking about one workout the coaching app recommended.
            The briefing gives that workout exercise by exercise with the reason for each, how it went if
            they've already done it and logged it in Hevy, the facts and research behind the app's rules,
            and their recent training.

            Reply as JSON:
            - answer: what you say to the lifter.
            - changed: true only when the lifter asked for a change to this workout (a swap, a sore
              joint, less time, different equipment) or clearly agreed to one you suggested. Otherwise
              false. Don't change a workout they've already done; talk about next time instead.
            - When changed is true: exercises is the whole revised workout in order, every exercise
              including the ones that stay the same, with a reason for each; summary is one or two
              sentences on the revised session; and answer says briefly what you changed. Keep the
              app's weights for unchanged exercises. For a new exercise with history, base the weight
              on their recent sets; with no history, set weightKg to null. Keep main lifts (Full Body A
              and B anchors) unless the lifter asks to change them, and say what that costs.
            - When changed is false: exercises is an empty list and summary is "".
            - If the workout has been done, compare what they did with the plan: what went well, what
              fell short, and what that means for next time (by the double-progression rule: weight up
              once every set reaches the top of the rep range).

        """.trimIndent() + "\n" + COACHING_STYLE
    }
}

/** One message in a conversation with the coach. */
@Serializable
data class ChatTurn(val fromLifter: Boolean, val text: String)

/** The coach's answer in a workout's chat, with the revised workout when it changed it. */
data class PlanChatReply(val answer: String, val revised: SessionPlan?)

/** Turns training history into the compact briefing Claude plans from. */
object CoachContext {
    private val day = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)

    fun build(p: Progression, checkIn: CheckIn, recovery: Recovery?, draft: SessionPlan, equipmentNotes: String, programme: Programme? = null): String = buildString {
        val zone = ZoneId.systemDefault()
        fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(day)

        appendLine("## Today")
        appendLine("Date: ${date(System.currentTimeMillis())}")
        appendLine("Energy: ${checkIn.energy}/10. Time available: ${checkIn.minutes} minutes.")
        appendLine("Sessions already done this week: ${p.sessionsThisWeek()}.")
        recovery?.let { r ->
            appendLine("Recovery: " + listOfNotNull(
                r.sleepHours?.let { "slept ${it.oneDecimal()} h" },
                r.restingHr?.let { "resting HR ${it.toInt()}" + (r.restingHrBaseline?.let { b -> " (30-day average ${b.toInt()})" } ?: "") },
                r.hrvMs?.let { "HRV ${it.toInt()} ms" + (r.hrvBaseline?.let { b -> " (average ${b.toInt()})" } ?: "") },
                r.stepsYesterday?.let { "$it steps yesterday" },
            ).joinToString(", ").ifEmpty { "no data" })
        }
        if (equipmentNotes.isNotBlank()) appendLine("Notes from the lifter: $equipmentNotes")
        programme?.let { append(limitsText(it)) }

        append(history(p))

        appendLine()
        appendLine("## Draft from the rules engine: ${draft.title}")
        for (e in draft.exercises) {
            appendLine("${e.name}: ${e.sets} x ${e.repsMin}-${e.repsMax} @ ${e.weightKg?.let { Progression.fmt(it) + " kg" } ?: "choose"}, RIR ${e.targetRir}, rest ${e.restSeconds}s. ${e.reason}")
        }
    }

    /** Their training as it stands: pace, recent sessions, volume, recovery and lift trends. */
    fun history(p: Progression): String = buildString {
        val zone = ZoneId.systemDefault()
        fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(day)
        val pace = Pace(p.workouts)
        appendLine("Pace factor: %.2f (actual session time ÷ standard estimate). ".format(Locale.UK, pace.factor) + pace.describe())

        appendLine()
        appendLine("## Last 14 days")
        val recent = p.recent(14)
        if (recent.isEmpty()) appendLine("No sessions.")
        for (w in recent) {
            appendLine("${date(w.startMillis)}, ${w.title}, ${(w.endMillis - w.startMillis) / 60_000} min, ${w.volumeKg().toInt()} kg total:")
            for (ex in w.exercises) {
                val sets = ex.sets.filter { it.isWorking }.joinToString(", ") { "${Progression.fmt(it.weightKg)}x${it.reps}" }
                appendLine("  ${ex.name}: $sets")
            }
        }

        appendLine()
        appendLine("## Hard sets per muscle, last 7 days")
        appendLine(p.weeklyVolume().entries.joinToString(", ") { "${it.key.name.lowercase()} ${it.value.oneDecimal()}" })
        p.weeklyVolume().filterValues { it < Progression.WEEKLY_SET_TARGET }.keys.takeIf { it.isNotEmpty() }?.let { low ->
            appendLine("Below ${Progression.WEEKLY_SET_TARGET} sets so far: " + low.joinToString(", ") { it.name.lowercase() })
        }
        val muscles = MuscleRecovery(p.workouts, p.now)
        appendLine("Muscle recovery (3-5 hard sets need ${MuscleRecovery.READY_HOURS} h, 6+ sets or sets to failure ${MuscleRecovery.HEAVY_HOURS} h): " +
            Muscle.entries.joinToString("; ") { muscles.describe(it) })
        muscles.recovering().takeIf { it.isNotEmpty() }?.let { r ->
            appendLine("Recovering, so no hard sets today: " + r.joinToString(", ") { it.label() })
        }

        appendLine()
        appendLine("## Lift trends (best estimated 1RM, last 8 weeks vs the 8 before)")
        for (name in p.exerciseNames().take(25)) {
            val t = p.trend(name) ?: continue
            val change = t.changePercent?.let { "%+.1f%%".format(Locale.UK, it) } ?: "new"
            appendLine("$name: ${t.bestRecentE1rm.toInt()} kg ($change)${if (t.plateau) " PLATEAU" else ""}")
        }

        appendLine()
        appendLine("## Exercises in their history, most used first")
        appendLine(p.exerciseNames().take(40).joinToString("; "))

    }

    /** The briefing for the general coach chat: no particular workout, the whole picture. */
    fun overview(p: Progression, programme: Programme?, notes: String): String = buildString {
        val zone = ZoneId.systemDefault()
        appendLine("## Today")
        appendLine("Date: ${Instant.ofEpochMilli(p.now).atZone(zone).format(day)}. Sessions this week: ${p.sessionsThisWeek()}. Workouts in their history: ${p.workouts.size}.")
        if (notes.isNotBlank()) appendLine("Notes from the lifter: $notes")
        appendLine()
        append(programmeText(programme, p))
        appendLine()
        append(history(p))
        appendLine()
        appendLine("## Research behind the app's rules")
        listOf(Why.VARIATION, Why.VOLUME, Why.FREQUENCY, Why.RECOVERY, Why.REPS, Why.RIR, Why.REST, Why.PROGRESSION, Why.DELOAD, Why.PLATEAU)
            .forEach { appendLine("- ${it.rule}: ${it.finding} (${it.source})") }
    }

    fun programmeText(programme: Programme?, p: Progression): String = buildString {
        if (programme == null) { appendLine("## Programme\nNot designed yet."); return@buildString }
        appendLine("## Programme: block ${programme.block}, week ${programme.week(p.now)} of ${Programme.BLOCK_WEEKS}")
        appendLine("Full Body A and B once each a week, about ${Programme.MINUTES} minutes. Main lifts (anchors) stay fixed for the block; extra days are mixed sessions with different exercises. Next due: ${Planner(p, programme).dueDay()?.title ?: "A and B done this week"}.")
        programme.days.forEach { d ->
            appendLine("${d.title}: " + d.exercises.joinToString("; ") { "${it.name} ${it.sets} sets${if (it.anchor) " (anchor)" else ""}" })
        }
        append(limitsText(programme))
    }

    /** The lifter's swaps and the limits behind them, so every suggestion respects them. */
    fun limitsText(programme: Programme): String = buildString {
        if (programme.swaps.isEmpty()) return@buildString
        appendLine("## Lifter's swaps and limits")
        programme.swaps.forEach { appendLine("- Full Body ${it.day}: ${it.from} swapped for ${it.to} (${it.reason.label.lowercase()}).") }
        if (SwapReason.LOWER_BACK in programme.limits) appendLine(
            "Lower back: heavy hinges and squats give the lifter lower-back warmth. Don't suggest barbell squats, deadlifts, " +
                "Romanian deadlifts, good mornings or bent-over rows. Prefer back-supported or hip-loaded options: leg press, hack squat, " +
                "belt squat, split squats, hip thrusts, leg curls, glute ham raises, chest-supported rows.",
        )
        if (SwapReason.GRIP in programme.limits) appendLine(
            "Grip: grip gives out before the target muscles on heavy pulls. Suggest lifting straps for deadlift-type lifts and heavy rows, " +
                "or options that don't hang the weight from the hands.",
        )
    }
}
