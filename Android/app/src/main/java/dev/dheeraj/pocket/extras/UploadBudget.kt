package dev.dheeraj.pocket.extras

/**
 * Decimal byte ceilings are exclusive. For one combined upload, reserve the last byte once,
 * split the rest evenly, and let later photos reuse whatever earlier photos did not spend.
 */
internal class UploadBudget(
    val limit: Long,
    val together: Boolean,
    count: Int,
) {
    init { require(count > 0 && limit >= 2) }

    private var remaining = count
    var used: Long = 0
        private set

    fun nextLimit(): Long {
        check(remaining > 0)
        return if (together) (limit - 1 - used) / remaining + 1 else limit
    }

    fun record(actual: Long) {
        require(actual in 1 until nextLimit())
        used += actual
        remaining--
    }

    fun verified() = remaining == 0 && (!together || used in 1 until limit)
}
