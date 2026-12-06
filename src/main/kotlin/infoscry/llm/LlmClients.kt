package infoscry.llm

/** Builds the non-streaming client a profile's provider speaks. */
object LlmClients {

    fun completion(profile: LlmProfile, environment: (String) -> String? = System::getenv): LlmCompletionClient =
        when (profile.provider) {
            LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(profile, environment)
            LlmProvider.ANTHROPIC -> AnthropicClient(profile, environment)
        }
}
