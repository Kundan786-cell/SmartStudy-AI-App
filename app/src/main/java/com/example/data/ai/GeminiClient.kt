package com.example.data.ai

sealed interface AiMentorAvailability {
    data object TemporarilyUnavailable : AiMentorAvailability
}

class AiMentorUnavailableException(
    message: String = GeminiClient.UNAVAILABLE_MESSAGE
) : IllegalStateException(message)

object GeminiClient {
    const val UNAVAILABLE_MESSAGE =
        "AI Mentor is temporarily unavailable while secure AI setup is being completed."

    fun getAvailability(): AiMentorAvailability = AiMentorAvailability.TemporarilyUnavailable

    fun isAvailable(): Boolean = false

    suspend fun generateAcademicResponse(
        prompt: String,
        systemInstruction: String = ""
    ): Result<String> = Result.failure(AiMentorUnavailableException())
}
