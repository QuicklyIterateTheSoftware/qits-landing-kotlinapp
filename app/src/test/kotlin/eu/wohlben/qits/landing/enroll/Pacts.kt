package eu.wohlben.qits.landing.enroll

import au.com.dius.pact.consumer.dsl.DslPart
import au.com.dius.pact.consumer.dsl.PactDslJsonBody
import au.com.dius.pact.core.model.V4Interaction
import au.com.dius.pact.core.model.V4Pact
import au.com.dius.pact.core.support.Json

/** The consumer's name in every pact: the repository name. */
const val CONSUMER = "qits-landing-kotlinapp"

/**
 * Stamps each interaction with what the platform reads from a pact: `comments.references.qits-call`
 * (the provider's operation) and `qits-trigger` (what in the app makes the call).
 */
fun V4Pact.referencing(provider: String, operationId: String, trigger: Map<String, String>): V4Pact = apply {
    for (interaction in interactions) {
        (interaction as V4Interaction).comments["references"] = Json.toJson(
            mapOf(
                "qits-call" to mapOf("app" to provider, "operationId" to operationId),
                "qits-trigger" to mapOf("app" to CONSUMER) + trigger,
            ),
        )
    }
}

/** Closes an entry of a `minArrayLike` and the array: the body around it. */
fun DslPart.closeArrayOf(): PactDslJsonBody = closeObject()!!.closeArray()!! as PactDslJsonBody
