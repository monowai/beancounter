package com.beancounter.agent.vision

private const val FENCE = "```"

/**
 * A model's JSON reply without the Markdown code fence a model behind a gateway may wrap it in:
 * the opening fence and whatever language it names, on its own line or not, and anything from
 * the closing fence on, when there is one.
 */
internal fun withoutCodeFence(reply: String): String {
    val text = reply.trim()
    if (!text.startsWith(FENCE)) return text
    return text
        .removePrefix(FENCE)
        .dropWhile(Char::isLetterOrDigit)
        .substringBeforeLast(FENCE)
        .trim()
}