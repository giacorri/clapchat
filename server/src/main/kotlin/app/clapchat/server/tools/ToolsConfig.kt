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
    /** An ffmpeg built with vid.stab for Stabilize; null uses the server's own ffmpeg. Stabilize is offered only when one has it. */
    val stabilizeFfmpeg: String? = null,
    /** Longest source window that can be stabilized or have its background removed, in seconds. */
    val fixMaxSeconds: Double = 60.0,
    /** Robust Video Matting ONNX model for Remove background; null downloads rvm_mobilenetv3_fp32.onnx into the models folder. */
    val matteModel: String? = null,
    /** YOLOX-tiny ONNX file for Reframe; null downloads it once, like the matting model. */
    val personModel: String? = null,
    /** "auto" (the platform's accelerator when onnxruntime has one, else the CPU) or "cpu" for Remove background. */
    val matteDevice: String = "auto",
    /** A stabilized or background-free file no clip has used for this long is deleted; the same fix is then made again. */
    val fixKeepHours: Double = 24.0,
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
                stabilizeFfmpeg = get("STABILIZE_FFMPEG"),
                fixMaxSeconds = get("FIX_MAX_SECONDS")?.toDouble() ?: d.fixMaxSeconds,
                matteModel = get("MATTE_MODEL"),
                personModel = get("PERSON_MODEL"),
                matteDevice = get("MATTE_DEVICE") ?: d.matteDevice,
                fixKeepHours = get("FIX_KEEP_HOURS")?.toDouble() ?: d.fixKeepHours,
            )
        }
    }
}
