package app.clapchat.server

import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.Pairing
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val log = LoggerFactory.getLogger("clapchat")

/**
 * `clapchat-server` runs the server; `clapchat-server pair` prints the pairing QR code and exits;
 * `clapchat-server pair --png <file>` also writes it as an image.
 */
fun main(args: Array<String>) {
    val config = Config.fromEnv()
    config.dataDir.createDirectories()
    val token = config.token ?: storedToken(config.dataDir.resolve("token"))

    if (args.firstOrNull() == "pair") {
        printPairing(config, token)
        val png = args.indexOf("--png").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
        if (png != null) {
            val urls = ServerAddresses.all(config)
            if (urls.isEmpty()) { System.err.println("No address to put in the code: set CLAPCHAT_PUBLIC_URLS."); kotlin.system.exitProcess(2) }
            qrPng(Pairing(urls, token).toUri(), Path.of(png))
            println("Pairing code written to $png")
        }
        return
    }

    val services = Services(config, token)
    services.assets.resume()
    log.info("Clapchat server {} on {}:{}, data in {}, backend {}", Version.current, config.host, config.port, config.dataDir.toAbsolutePath(), services.backend.kind)
    printPairing(config, token)
    embeddedServer(Netty, port = config.port, host = config.host) { clapchat(services) }.start(wait = true)
}

/** Reads the token kept in the data directory, creating it (owner-only) the first time. */
fun storedToken(file: Path): String {
    if (file.exists()) return file.readText().trim()
    val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    file.writeText(token)
    runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
    return token
}

private fun printPairing(config: Config, token: String) {
    val urls = ServerAddresses.all(config)
    if (urls.isEmpty()) {
        println("Set CLAPCHAT_PUBLIC_URLS (the addresses the phone uses) to get a pairing QR code. Token is in ${config.dataDir.resolve("token")}.")
        return
    }
    val uri = Pairing(urls, token).toUri()
    println("\nPair the Clapchat app: scan this code in Settings → Pair with server\n")
    println(qr(uri))
    println("The app uses whichever of these answers: ${urls.joinToString()}")
    println("Or enter by hand: server ${urls.first()}, token in ${config.dataDir.resolve("token")}. MCP endpoint: ${urls.first()}${ApiPaths.MCP}\n")
}

/** The QR code as a PNG, 8 px per module with a quiet zone, for printing or sharing. */
fun qrPng(text: String, target: Path, moduleSize: Int = 8) {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
    val img = java.awt.image.BufferedImage(m.width * moduleSize, m.height * moduleSize, java.awt.image.BufferedImage.TYPE_BYTE_BINARY)
    for (y in 0 until img.height) for (x in 0 until img.width) {
        img.setRGB(x, y, if (m[x / moduleSize, y / moduleSize]) 0x000000 else 0xFFFFFF)
    }
    target.parent?.createDirectories()
    javax.imageio.ImageIO.write(img, "png", target.toFile())
}

/** The QR code as terminal text, two modules per character row. */
fun qr(text: String): String {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L))
    val sb = StringBuilder()
    var y = 0
    while (y < m.height) {
        for (x in 0 until m.width) {
            val top = m[x, y]
            val bottom = y + 1 < m.height && m[x, y + 1]
            // Light on dark terminals: print the light modules.
            sb.append(when {
                !top && !bottom -> '█'
                !top -> '▀'
                !bottom -> '▄'
                else -> ' '
            })
        }
        sb.append('\n')
        y += 2
    }
    return sb.toString()
}
