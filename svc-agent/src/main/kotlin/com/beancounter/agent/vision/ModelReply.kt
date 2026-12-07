package com.beancounter.agent.vision

/** A model's JSON reply without the Markdown code fence a model behind a gateway may wrap it in. */
internal fun withoutCodeFence(reply: String): String =
    reply
        .trim()
        .removePrefix("```json")
        .removePrefix("```")
        .removeSuffix("```")