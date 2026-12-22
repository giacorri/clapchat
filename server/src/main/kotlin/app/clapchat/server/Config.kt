package app.clapchat.server

import app.clapchat.server.agent.AgentConfig
import app.clapchat.server.tools.ToolsConfig
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Every setting of the server, read from the environment with sane defaults. The full list with
 * explanations is in docs/SERVER.md and deploy/.env.example.
 */
data class Config(
    val host: String = "0.0.0.0",
    val port: Int = 8790,
    /**
     * Every URL the phone may use to reach this server (home network, VPN name and IP, public URL), in
     * order of preference; all go into the pairing QR code and the app picks the one that answers.
     */
    val publicUrls: List<String> = emptyList(),
    /** Add the addresses of this machine's private and VPN network interfaces to [publicUrls]. */
    val detectAddresses: Boolean = false,
    /** Bearer token for the app and the MCP endpoint; generated and stored in [dataDir] when unset. */
    val token: String? = null,
    val dataDir: Path = Path("data"),
    /** Originals of uploaded media. Must be readable by the editing backend (see [OpenChatCutConfig.mediaDir]). */
    val mediaDir: Path = dataDir.resolve("media"),
    val ffmpeg: String = "ffmpeg",
    val ffprobe: String = "ffprobe",
    /** Short side of preview proxies in pixels. */
    val proxyShortSide: Int = 540,
    /** "cpu" (libx264) or "nvenc" (h264_nvenc) for proxies. */
    val proxyEncoder: String = "cpu",
    val maxUploadBytes: Long = 8L * 1024 * 1024 * 1024,
    /** Which editing backend renders exports: "openchatcut" or "none" (exports disabled). */
    val backend: String = "openchatcut",
    val fastExport: Boolean = true,
    val openChatCut: OpenChatCutConfig = OpenChatCutConfig(),
    val tools: ToolsConfig = ToolsConfig(),
    val agent: AgentConfig = AgentConfig(),
) {
    /** The URL shown first and used by 0.1 apps. */
    val publicUrl: String? get() = publicUrls.firstOrNull()

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun get(k: String) = env["CLAPCHAT_$k"]?.takeIf { it.isNotBlank() }
            val data = get("DATA_DIR")?.let { Path(it) } ?: Path("data")
            return Config(
                host = get("HOST") ?: "0.0.0.0",
                port = get("PORT")?.toInt() ?: 8790,
                publicUrls = (listOfNotNull(get("PUBLIC_URL")) + (get("PUBLIC_URLS")?.split(',', ' ', '\n') ?: emptyList()))
                    .map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct(),
                detectAddresses = get("DETECT_ADDRESSES")?.toBooleanStrictOrNull() ?: false,
                token = get("TOKEN"),
                dataDir = data,
                mediaDir = get("MEDIA_DIR")?.let { Path(it) } ?: data.resolve("media"),
                ffmpeg = get("FFMPEG") ?: "ffmpeg",
                ffprobe = get("FFPROBE") ?: "ffprobe",
                proxyShortSide = get("PROXY_SHORT_SIDE")?.toInt() ?: 540,
                proxyEncoder = get("PROXY_ENCODER") ?: "cpu",
                maxUploadBytes = get("MAX_UPLOAD_BYTES")?.toLong() ?: (8L * 1024 * 1024 * 1024),
                backend = get("BACKEND") ?: "openchatcut",
                fastExport = get("FAST_EXPORT")?.lowercase() !in setOf("false", "0"),
                openChatCut = OpenChatCutConfig(
                    url = env["OPENCHATCUT_URL"]?.trimEnd('/') ?: "http://openchatcut:5199",
                    mcpPath = env["OPENCHATCUT_MCP_PATH"] ?: "/api/external-mcp/mcp",
                    token = env["OPENCHATCUT_MCP_TOKEN"],
                    hostHeader = env["OPENCHATCUT_HOST_HEADER"]?.takeIf { it.isNotBlank() },
                    mediaDir = env["OPENCHATCUT_MEDIA_DIR"]?.trimEnd('/'),
                    exportTimeoutSeconds = env["OPENCHATCUT_EXPORT_TIMEOUT_SECONDS"]?.toLong() ?: 3600,
                ),
                tools = ToolsConfig.fromEnv(env),
                agent = AgentConfig.fromEnv(env),
            )
        }
    }
}

data class OpenChatCutConfig(
    val url: String = "http://openchatcut:5199",
    val mcpPath: String = "/api/external-mcp/mcp",
    val token: String? = null,
    /** Host header to send, for editors that accept only their own host name (e.g. "127.0.0.1:5199"). */
    val hostHeader: String? = null,
    /** Where OpenChatCut sees [Config.mediaDir]; it must be inside its AGENT_IMPORT_ROOTS. */
    val mediaDir: String? = null,
    val exportTimeoutSeconds: Long = 3600,
)
