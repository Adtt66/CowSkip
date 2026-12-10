package li.gkd.app.subscription

import kotlinx.serialization.Serializable

/** Serializable coordinate failure shared by validation, action results and diagnostics. */
@Serializable
data class PositionError(
    val field: String,
    val code: String,
    val source: String? = null,
    val startIndex: Int? = null,
    val endIndex: Int? = null,
    val detail: String? = null,
    val inputs: Map<String, Double>? = null,
) {
    val description: String
        get() = buildString {
            append(this@PositionError.field)
            source?.let { append(": ").append(it) }
            append(" — ").append(code)
            if (startIndex != null && endIndex != null)
                append(" [").append(startIndex).append(", ").append(endIndex).append(')')
            detail?.let { append(": ").append(it) }
        }

    fun at(parent: String): PositionError = copy(field = "$parent.$field")
}

class PositionCalculationException(val error: PositionError, cause: Throwable? = null) :
    IllegalArgumentException(error.code, cause)
