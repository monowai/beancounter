package com.beancounter.agent

import com.beancounter.agent.review.AssetReviewKey
import org.springframework.stereotype.Component

/** Whether a request may run, decided once before anything is recorded. */
sealed interface Admission {
    /** No LLM is configured; [request] is the planned turn, for the reply. */
    data class NoLlm(
        val request: AgentQuery
    ) : Admission

    /** Refused with the stable [code]; [label] is what the caller asked about. */
    data class Refused(
        val code: String,
        val label: String
    ) : Admission

    /**
     * The turn may run: answered from the cached review [hit] stored under
     * [reviewKey], when [meter] is null because nothing is counted, or live and
     * counted against [meter] when metered.
     */
    data class Admitted(
        val plan: Plan,
        val reviewKey: AssetReviewKey?,
        val hit: String?,
        val meter: String?
    ) : Admission
}

/** Plans a request and decides, once, whether it may run. */
@Component
class TurnAdmission(
    private val planner: TurnPlanner,
    private val metering: TurnMetering,
    private val routing: ModelRouting
) {
    /**
     * Admit [body]. A bad request (see [TurnPlanner.plan]) throws. A caller
     * whose email address is not confirmed is refused everything. A cached
     * Asset Review is looked up before the quota is asked, so a hit is
     * served free, without asking who the caller is; a refused turn is
     * refused before its question is recorded, so an exhausted caller leaves
     * no residue.
     */
    fun admit(body: AgentQuery): Admission {
        val plan = planner.plan(body)
        return when {
            !routing.available -> Admission.NoLlm(plan.request)
            !metering.verified() -> Admission.Refused(TurnFailure.EMAIL_UNVERIFIED, plan.label)
            else -> cachedOrLive(body, plan)
        }
    }

    private fun cachedOrLive(
        body: AgentQuery,
        plan: Plan
    ): Admission {
        val reviewKey = planner.reviewKeyFor(body, plan)
        val hit = reviewKey?.let { planner.cachedReview(it, body.refresh) }
        return if (hit != null) Admission.Admitted(plan, reviewKey, hit, meter = null) else live(body, plan, reviewKey)
    }

    /** Admit [plan] to the model, or refuse it when its caller has no turn to spend. */
    private fun live(
        body: AgentQuery,
        plan: Plan,
        reviewKey: AssetReviewKey?
    ): Admission {
        val meter = metering.meterFor(body, plan)
        return metering.refusalFor(meter)?.let { Admission.Refused(it, plan.label) }
            ?: Admission.Admitted(plan, reviewKey, hit = null, meter)
    }
}