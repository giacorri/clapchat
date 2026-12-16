package app.clapchat.server.tools

/** Settings of the server tools (captions, slow motion, ...). Every variable is listed in docs/SERVER.md. */
data class ToolsConfig(
    /** "cpu" (libx264) or "nvenc" (h264_nvenc) for files the tools write. */
    val encoder: String = "cpu",
    /** Niceness of the heavy ffmpeg and Python processes; null runs them at normal priority. */
    val nice: Int? = 19,
    /** Parallel workers for slow motion and CPU threads for speech recognition. */
    val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
    /** Python interpreter that has faster-whisper and OpenCV (server/tools/requirements.txt). */
    val python: String = "python3",
    /** Path of clapchat_ai.py; null uses the copy bundled in the server. */
    val helper: String? = null,
    /** faster-whisper model: tiny, base, small, medium, large-v3, or a local folder. */
    val whisperModel: String = "small",
    /** "cpu" or "cuda". */
    val whisperDevice: String = "cpu",
    val whisperComputeType: String = "int8",
    /** Where speech models are downloaded on first use; null uses HF_HOME. */
    val modelsDir: String? = null,
    /** rife-ncnn-vulkan binary for slow motion; null uses ffmpeg's motion interpolation. */
    val rifeBin: String? = null,
    /** RIFE model folder; null uses rife-v4.6 next to the binary. */
    val rifeModel: String? = null,
    /** Vulkan GPU id for RIFE (-1 for CPU); null lets RIFE pick. */
    val rifeGpu: String? = null,
    /** RNNoise model (.rnnn) for speech denoising with arnndn; null uses ffmpeg's FFT denoiser only. */
    val rnnoiseModel: String? = null,
    /** Longest source window that can be reversed, in seconds. */
    val reverseMaxSeconds: Double = 60.0,
    /** Longest source window that can be slowed down, in seconds. */
    val slowMotionMaxSeconds: Double = 15.0,
    /** A tool step taking longer than this fails. */
    val timeoutSeconds: Long = 3600,
) {
    companion object {
        fun fromEnv(env: Map<String, String>): ToolsConfig {
            fun get(k: String) = env["CLAPCHAT_$k"]?.takeIf { it.isNotBlank() }
            val d = ToolsConfig()
            return ToolsConfig(
                encoder = get("TOOLS_ENCODER") ?: get("PROXY_ENCODER") ?: d.encoder,
                nice = when (val n = get("TOOLS_NICE")) { null -> d.nice; "off" -> null; else -> n.toInt() },
                threads = get("TOOLS_THREADS")?.toInt()?.coerceAtLeast(1) ?: d.threads,
                python = get("PYTHON") ?: d.python,
                helper = get("AI_HELPER"),
                whisperModel = get("WHISPER_MODEL") ?: d.whisperModel,
                whisperDevice = get("WHISPER_DEVICE") ?: d.whisperDevice,
                whisperComputeType = get("WHISPER_COMPUTE_TYPE") ?: d.whisperComputeType,
                modelsDir = get("MODELS_DIR"),
                rifeBin = get("RIFE_BIN"),
                rifeModel = get("RIFE_MODEL"),
                rifeGpu = get("RIFE_GPU"),
                rnnoiseModel = get("RNNOISE_MODEL"),
                reverseMaxSeconds = get("REVERSE_MAX_SECONDS")?.toDouble() ?: d.reverseMaxSeconds,
                slowMotionMaxSeconds = get("SLOWMO_MAX_SECONDS")?.toDouble() ?: d.slowMotionMaxSeconds,
                timeoutSeconds = get("TOOLS_TIMEOUT_SECONDS")?.toLong() ?: d.timeoutSeconds,
            )
        }
    }
}
