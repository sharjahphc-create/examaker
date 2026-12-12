package com.example.core.model

import com.squareup.moshi.JsonWriter
import okio.Buffer
import java.security.MessageDigest

/**
 * Produces canonical OpenAPI AnswerPayload JSON (keys sorted alphabetically, no whitespace, UTF-8)
 * and computes `answersSha256Hex` matching `api/openapi.yaml` `x-test-vectors.answersHash`.
 */
object CanonicalAnswerHash {

    fun toCanonicalWireJson(questionType: QuestionType, payload: AnswerPayload): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            if (payload.isCleared || payload.isEmpty()) {
                writer.name("cleared").value(true)
                writer.name("type").value(questionType.name)
            } else {
                when (questionType) {
                    QuestionType.SINGLE_CHOICE -> {
                        payload.selectedOptionId?.let { writer.name("selected").value(it) }
                        writer.name("type").value(questionType.name)
                    }
                    QuestionType.MULTIPLE_SELECT -> {
                        writer.name("selected")
                        writer.beginArray()
                        payload.selectedOptionIds.forEach { writer.value(it) }
                        writer.endArray()
                        writer.name("type").value(questionType.name)
                    }
                    QuestionType.TRUE_FALSE -> {
                        writer.name("type").value(questionType.name)
                        payload.booleanAnswer?.let { writer.name("value").value(it) }
                    }
                    QuestionType.SHORT_ANSWER -> {
                        payload.textAnswer?.let { writer.name("text").value(it) }
                        writer.name("type").value(questionType.name)
                    }
                }
            }
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    /**
     * Exact algorithm from `api/openapi.yaml` `x-test-vectors.answersHash`:
     * - Omit cleared/empty answers
     * - Sort by questionId ascending
     * - One line per question: `<questionId>\t<canonicalJson>\n`
     * - SHA-256 of UTF-8 bytes as 64 lowercase hex chars
     */
    fun computeAnswersSha256Hex(
        acceptedAnswers: Map<String, Pair<QuestionType, AnswerPayload>>,
    ): String {
        val canonicalText = buildString {
            acceptedAnswers.entries
                .filter { !it.value.second.isEmpty() }
                .sortedBy { it.key }
                .forEach { (questionId, typeAndPayload) ->
                    append(questionId)
                    append('\t')
                    append(toCanonicalWireJson(typeAndPayload.first, typeAndPayload.second))
                    append('\n')
                }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalText.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
