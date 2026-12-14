package ai.pieto.app.phone.skills

import ai.pieto.app.phone.PhoneAction
import ai.pieto.app.phone.PhoneScreen
import ai.pieto.app.phone.PhoneTasks
import ai.pieto.app.phone.TargetInfo
import ai.pieto.app.phone.a11y.ScreenElement
import ai.pieto.app.phone.runtime.PlanAction
import ai.pieto.app.phone.runtime.PlanCondition
import ai.pieto.app.phone.runtime.PlanSelector
import ai.pieto.app.phone.runtime.RuntimeFrame

/**
 * Minimal no-op stubs for DSH-Go's optional `phone/skills/` recording/replay layer,
 * allowing real [ai.pieto.app.phone.PhoneCore], [ai.pieto.app.phone.a11y.MainScreenDriver],
 * and [ai.pieto.app.phone.runtime.PhoneInterpreter] to run unmodified without skill persistence.
 */
data class PhoneSkillNavigationWitness(
    val uid: Int,
    val version: Long,
    val updated: Long,
    val signingDigest: String,
)

object PhoneSkillRoute {
    enum class Op { SELECT_OPTION }

    sealed interface Value {
        data class OptionLiteral(val value: String) : Value
    }

    sealed interface Post {
        data object OptionSelected : Post
    }

    data class Step(
        val op: Op,
        val slot: String,
        val screen: PhoneScreen,
        val page: String,
        val control: String,
        val value: Value,
        val post: Post,
    )

    data class Route(
        val descriptorId: String = "",
        val slots: List<String> = emptyList(),
        val parameters: List<String> = emptyList(),
        val steps: List<Step> = emptyList(),
    )
}

class PhoneSkillReplaySelections {
    data class App(
        val packageName: String,
        val uid: Int,
        val version: Long,
        val updated: Long,
        val signers: String,
    )

    data class Request(val name: String, val revision: String)
    data class Bundle(val route: PhoneSkillRoute.Route, val routeSha256: String)

    data class Selection(
        val invocation: String,
        val request: Request,
        val bundle: Bundle,
        val app: App,
        val sourceCurrent: () -> Boolean = { false },
    )

    fun current(selection: Selection): Boolean = false
    fun dispatched(selection: Selection) {}
    fun dispatchUncertain(selection: Selection) {}
    fun failedPost(selection: Selection) {}
    fun completed(selection: Selection): Boolean = false
    fun verified(selection: Selection) {}
}

class PhoneSkillOutcomes {
    enum class Result { SAVED, UNCHANGED, FAILED }
    data class Key(val name: String, val revision: String, val routeSha256: String)

    fun begin(invocation: String, key: Key): Result = Result.FAILED
    fun markDispatch(invocation: String): Result = Result.FAILED
}

class PhoneTaskTrace {
    companion object {
        internal const val MAX_BYTES = 256 * 1024
    }
    enum class Gap { UNSUPPORTED_EFFECT, UNCERTAIN_RESULT, LIST_COLLECTION }
    class Ticket(val index: Int = 0)

    fun start(owner: PhoneTasks.Owner) {}
    fun actionCount(owner: PhoneTasks.Owner): Int? = null
    fun markIncomplete(owner: PhoneTasks.Owner, gap: Gap? = null) {}
    fun confirmationUnresolved(owner: PhoneTasks.Owner) {}
    fun beginOpen(owner: PhoneTasks.Owner, screen: PhoneScreen, packageName: String): Ticket? = null
    fun beginAction(owner: PhoneTasks.Owner, action: PhoneAction, target: TargetInfo?, packageName: String? = null): Ticket? = null
    fun updateTarget(ticket: Ticket?, owner: PhoneTasks.Owner, actual: TargetInfo, packageName: String?) {}
    fun finish(
        ticket: Ticket?,
        ok: Boolean,
        staleSnapshot: Boolean,
        readable: Boolean,
        navigationWitness: PhoneSkillNavigationWitness? = null,
        screenChanged: Boolean? = null,
    ) {}
    fun fail(ticket: Ticket?) {}
    fun handoffRequested(owner: PhoneTasks.Owner) {}
    fun handoffContinued(owner: PhoneTasks.Owner) {}
}

object PhoneSkillClippedSources {
    internal const val MAX_WORK = 2_000_000
    internal class Budget { internal var remaining = MAX_WORK }
    internal data class DisplayDigest(val length: Int, val digest: String, val suffix: String?)
    class Fact internal constructor(
        internal val displays: List<DisplayDigest> = emptyList(),
        hashes: ByteArray = byteArrayOf(),
        val work: Int = 0,
        val limited: Boolean = false,
    ) {
        private val suffixes = hashes.copyOf()
        val retainedBytes: Int get() = 96 + displays.size * 162 + suffixes.size
        internal fun packed(): ByteArray = suffixes.copyOf()
    }
    class Source

    internal fun capture(displayed: String, source: String, cap: Int, budget: Budget): Fact? = null
    internal fun encode(facts: List<Fact>): ByteArray = byteArrayOf()
    internal fun decode(bytes: ByteArray): List<Fact>? = emptyList()

    fun observe(selector: PlanSelector.Literal, target: ScreenElement, frame: RuntimeFrame?): List<Fact> = emptyList()
    fun observeInputLabel(
        resolved: PlanSelector.Literal,
        target: ScreenElement,
        frame: RuntimeFrame?,
        inputLabel: String?,
    ): List<Fact> = emptyList()
    fun observePostconditions(postconditions: List<PlanCondition>, frame: RuntimeFrame?): List<Source> = emptyList()
}

object PhoneSkillSelectorProjection {
    fun mayBeClipped(selector: PlanSelector.Literal): Boolean = false
    fun observe(selector: PlanSelector.Literal, target: ScreenElement, frame: RuntimeFrame?): List<Int> = emptyList()
}

object PhoneSkillPostconditions {
    class Observation(
        val facts: List<PlanCondition> = emptyList(),
        val repairRegionFacts: Set<Int> = emptySet(),
    )

    val none = Observation()

    fun observe(
        action: PlanAction,
        resolved: PlanSelector.Literal?,
        nextSelector: PlanSelector?,
        before: RuntimeFrame?,
        after: RuntimeFrame?,
        repairRegion: PlanSelector.Literal?,
    ): Observation = none
}

object PhoneSkillPageKnowledge {
    fun candidateOwners(
        after: RuntimeFrame?,
        satisfiedExpect: PlanCondition?,
        postconditions: List<PlanCondition>,
    ): List<Boolean>? = null
}
