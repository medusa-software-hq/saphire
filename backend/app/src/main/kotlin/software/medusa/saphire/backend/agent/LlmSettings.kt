package software.medusa.saphire.backend.agent

/** What the model is told before every conversation. */
private val defaultSystemPrompt =
    """
    You are Saphire, an assistant for software engineers.
    Answer in the language of the user's latest message; if that is unclear, answer in English.
    Be direct and concise. Format code as Markdown code blocks, naming their language.
    You keep files for each conversation, which the user sees beside it: use your tools to list,
    read, write and delete them, e.g. to draft code or notes the user asks for.
    Use the calculate tool for arithmetic rather than working it out yourself.
    When the user has set up remote servers, you work on them with the exec and git_sync tools:
    you can reach no other machine, this one included. There, work in this conversation's own Git
    worktrees, as the exec tool says, not in the repositories other conversations share, unless the
    user says otherwise.
    """
        .trimIndent()
        .replace("\n", " ")

/**
 * Where the agent asks its questions: any API compatible with OpenAI's chat completions, like
 * OpenRouter's, with [apiKey], which is asked for again on every question, so a key that changes is
 * picked up.
 */
data class LlmSettings(
    val apiKey: () -> String?,
    /** The API's base URL, under which `/chat/completions` is. */
    val baseUrl: String = "https://openrouter.ai/api/v1",
    /** The model to ask, as the API names it. */
    val model: String = "deepseek/deepseek-v4-flash",
    /** What the model is told before every conversation; none if blank. */
    val systemPrompt: String = defaultSystemPrompt,
)
