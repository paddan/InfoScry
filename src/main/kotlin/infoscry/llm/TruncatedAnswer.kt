package infoscry.llm

/**
 * Marks an answer the provider stopped at the output limit.
 *
 * The mark is part of the answer's own text, so the stream, the stored conversation and a later export all
 * say the same thing and none of them can present half an answer as a whole one.
 */
object TruncatedAnswer {

    const val NOTE: String = "\n\n(The answer was cut off at the model's output limit.)"

    /** [answer] with [NOTE] at its end, once. */
    fun mark(answer: String): String = if (answer.endsWith(NOTE)) answer else answer + NOTE
}
