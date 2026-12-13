package com.simplechat.app.net

/** 编辑、解密、发出请求三处共用。错误只含行号和原因，绝不把用户的值带进异常。 */
internal object ProviderHeaders {
    const val MAX_COUNT = 32
    private val token = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val reserved = setOf(
        "authorization", "proxy-authorization", "x-api-key", "anthropic-version",
        "accept", "accept-encoding", "content-type", "content-length", "content-encoding",
        "host", "connection", "proxy-connection", "keep-alive", "transfer-encoding",
        "upgrade", "expect", "te", "trailer", "cookie", "set-cookie",
    )

    enum class Problem { NAME, RESERVED, DUPLICATE, VALUE, SIZE }
    data class Invalid(val index: Int, val problem: Problem)

    fun validate(rows: List<Pair<String, String>>): Invalid? {
        val names = mutableSetOf<String>()
        var total = 0
        rows.forEachIndexed { index, (name, value) ->
            val lower = name.lowercase()
            total += name.length + value.length
            val problem = when {
                index >= MAX_COUNT || total > 16_384 -> Problem.SIZE
                name.length > 128 || !token.matches(name) -> Problem.NAME
                lower in reserved -> Problem.RESERVED
                !names.add(lower) -> Problem.DUPLICATE
                value.isBlank() || value.length > 4096 || value.any { it !in ' '..'~' } -> Problem.VALUE
                else -> null
            }
            if (problem != null) return Invalid(index, problem)
        }
        return null
    }
}
