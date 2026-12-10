package software.medusa.saphire.backend.agent

/** How the agent runs its jobs. */
data class AgentSettings(
    /** How many jobs run at once. */
    val concurrency: Int = 4,
    /** How many times the model may be asked to answer one message, as it calls tools. */
    val maxSteps: Int = 20,
    /** How many times a job is started, e.g. after Saphire stopped mid-job, before it fails. */
    val maxAttempts: Int = 3,
)
