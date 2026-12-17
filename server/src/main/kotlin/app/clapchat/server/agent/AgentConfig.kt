package app.clapchat.server.agent

import java.io.File

/** Settings of the in-app agent. Every variable is listed in docs/SERVER.md. */
data class AgentConfig(
    /** "codex", "claude", "api", "off", or null to use the first one that is installed and logged in. */
    val brain: String? = null,
    /** Model name passed to the brain; null keeps each one's own default. */
    val model: String? = null,
    /** A turn that runs longer than this is stopped; the edits saved before stay. */
    val timeoutSeconds: Long = 300,
    /** Most model round trips in one turn. */
    val maxTurns: Int = 30,
    /** Where the agent's CLI reaches this server's MCP endpoint; null derives it from the listen address. */
    val mcpUrl: String? = null,
    val codexPath: String? = null,
    val claudePath: String? = null,
    val anthropicKey: String? = null,
    val anthropicUrl: String = "https://api.anthropic.com",
    /** Extra folders searched for the CLIs, since a service often runs with a bare PATH. */
    val searchPath: List<String> = defaultSearchPath(),
) {
    fun mcpUrl(host: String, port: Int): String {
        mcpUrl?.let { return it }
        val h = if (host == "0.0.0.0" || host == "::" || host.isBlank()) "127.0.0.1" else host
        return "http://${if (':' in h) "[$h]" else h}:$port/mcp"
    }

    companion object {
        fun fromEnv(env: Map<String, String>): AgentConfig {
            fun get(k: String) = env["CLAPCHAT_$k"]?.takeIf { it.isNotBlank() }
            val d = AgentConfig()
            return AgentConfig(
                brain = get("AGENT")?.lowercase(),
                model = get("AGENT_MODEL"),
                timeoutSeconds = get("AGENT_TIMEOUT_SECONDS")?.toLong() ?: d.timeoutSeconds,
                maxTurns = get("AGENT_MAX_TURNS")?.toInt() ?: d.maxTurns,
                mcpUrl = get("AGENT_MCP_URL"),
                codexPath = get("CODEX"),
                claudePath = get("CLAUDE"),
                anthropicKey = env["ANTHROPIC_API_KEY"]?.takeIf { it.isNotBlank() },
                anthropicUrl = env["ANTHROPIC_BASE_URL"]?.takeIf { it.isNotBlank() }?.trimEnd('/') ?: d.anthropicUrl,
                searchPath = (env["PATH"]?.split(File.pathSeparatorChar) ?: emptyList()) + defaultSearchPath(env["HOME"]),
            )
        }

        private fun defaultSearchPath(home: String? = System.getProperty("user.home")): List<String> =
            listOfNotNull(home?.let { "$it/.local/bin" }, home?.let { "$it/.local/node/bin" }, home?.let { "$it/.npm-global/bin" },
                "/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin")
    }
}
