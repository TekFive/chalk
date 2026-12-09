package org.tekfive.chalk.classification.pipeline

/** The characters the patterns of a pipeline may read over one piece of text. */
internal class RegexBudget(private val total: Long) {
    private var consumed = 0L

    fun consume(count: Long) {
        consumed += count
        if (consumed > total) {
            throw RegexLimitExceeded("The classification's regex budget is used up")
        }
    }
}

/** Thrown out of a regex match that read too many characters or ran too long. */
internal class RegexLimitExceeded(message: String) : RuntimeException(message)

/**
 * Text given to a regex matcher so that every character it reads is counted. Some expressions take very long on
 * some inputs, and a regex match cannot otherwise be stopped. The count and the clock are checked every
 * [CHECK_INTERVAL] reads, and the match ends with [RegexLimitExceeded] when either limit is passed.
 */
internal class BoundedText private constructor(
    private val text: CharSequence,
    private val meter: Meter,
) : CharSequence {
    constructor(text: CharSequence, maxReads: Long, deadlineNanos: Long, budget: RegexBudget) :
        this(text, Meter(maxReads, deadlineNanos, budget))

    override val length: Int
        get() = text.length

    override fun get(index: Int): Char {
        meter.count()
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        return BoundedText(text.subSequence(startIndex, endIndex), meter)
    }

    override fun toString(): String {
        return text.toString()
    }

    /** Charges the reads since the last check, so many short matches cannot avoid the budget. */
    fun finish() {
        meter.finish()
    }

    private class Meter(
        private val maxReads: Long,
        private val deadlineNanos: Long,
        private val budget: RegexBudget,
    ) {
        private var reads = 0L
        private var charged = 0L

        fun count() {
            reads++
            if (reads % CHECK_INTERVAL != 0L) {
                return
            }
            if (reads > maxReads) {
                throw RegexLimitExceeded("A pattern read more of a value than it is allowed")
            }
            if (System.nanoTime() - deadlineNanos >= 0) {
                throw RegexLimitExceeded("A pattern ran past its time limit")
            }
            charged = reads
            budget.consume(CHECK_INTERVAL)
        }

        fun finish() {
            val uncharged = reads - charged
            charged = reads
            budget.consume(uncharged)
        }
    }

    private companion object {
        const val CHECK_INTERVAL = 1024L
    }
}
