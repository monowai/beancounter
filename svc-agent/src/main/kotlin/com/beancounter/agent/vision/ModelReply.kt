package com.beancounter.agent.vision

private const val FENCE = "```"

/**
 * A model's JSON reply without the Markdown code fence a model behind a gateway may wrap it in:
 * the fence's first line, whatever language it names, and anything after the closing fence.
 */
internal fun withoutCodeFence(reply: String): String {
    val text = reply.trim()
    if (!text.startsWith(FENCE)) return text
    return text.substringAfter('\n').substringBeforeLast(FENCE).trim()
}