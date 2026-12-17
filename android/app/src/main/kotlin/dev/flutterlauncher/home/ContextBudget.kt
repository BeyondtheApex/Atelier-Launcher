package dev.flutterlauncher.home

@JvmRecord
internal data class ContextBudget(val contextLength: Int, val maxOutputTokens: Int) {
    init {
        if (maxOutputTokens < 1 || contextLength <= maxOutputTokens) {
            throw HostError("invalid_argument", "invalid_token_limits", R.string.studio_budget)
        }
    }

    fun inputLimit() = contextLength - maxOutputTokens
    fun compressionThreshold() = inputLimit() * 4L / 5
    fun summaryLimit() = maxOutputTokens.coerceAtMost(inputLimit() / 8).coerceAtLeast(1)

    companion object {
        const val DEFAULT_WINDOW = 32768
        const val DEFAULT_OUTPUT = 4096

        @JvmStatic fun parse(window: String, output: String): ContextBudget {
            val length = window.trim().toIntOrNull()
            val reserve = output.trim().toIntOrNull()
            if (length == null || reserve == null) throw HostError("invalid_argument", "invalid_token_number", R.string.studio_invalid_budget)
            return ContextBudget(length, reserve)
        }
    }
}
