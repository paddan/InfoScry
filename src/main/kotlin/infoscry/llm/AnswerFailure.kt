package infoscry.llm

import org.slf4j.Logger

/** What a person is told when the model call behind an answer failed. An [LlmError]'s message is fixed text and an HTTP status. */
internal fun LlmError.answerFailureMessage(): String = "the configured model could not answer the question: $message"

/**
 * Records why an answer failed: the failure's type and the provider's HTTP status, when there is one.
 *
 * The message and the stack trace stay out, because a failure's text can quote the question or a document.
 */
internal fun Logger.logAnswerFailure(event: String, failure: Throwable) {
    val record = atWarn().addKeyValue("error_type", failure::class.simpleName)
    (failure as? LlmError)?.statusCode?.let { record.addKeyValue("status_code", it) }
    record.log(event)
}
