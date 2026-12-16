package app.clapchat.server

import app.clapchat.shared.api.Pairing
import app.clapchat.shared.api.PairingRead
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.detector.Detector
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The PNG a phone camera reads from a screen: it must decode back to the same pairing, with room to spare. */
class PairingQrTest {
    // The shape of a real code: a home address, a VPN name and a 32-byte token.
    private val pairing = Pairing(listOf("http://192.168.1.76:8790", "https://clapchat.box.tailnet.ts.net"), "A1b2-C3d4_".repeat(4) + "xyz")

    @Test fun thePngDecodesToTheSamePairingThroughTheAppParser() {
        val f = Files.createTempFile("pair", ".png")
        try {
            qrPng(pairing.toUri(), f)
            val img = ImageIO.read(f.toFile())
            val px = IntArray(img.width * img.height).also { img.getRGB(0, 0, img.width, img.height, it, 0, img.width) }
            val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(img.width, img.height, px)))
            val text = QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true)).text
            assertEquals(PairingRead.Ok(pairing), Pairing.read(text))

            // Dense codes fail on a phone pointed at a monitor: keep modules big and the symbol small.
            val modules = Detector(bitmap.blackMatrix).detect().bits.width
            assertTrue(modules <= 53, "QR version too high: $modules modules")
            val moduleSize = img.width / (modules + 2 * 4)
            assertTrue(moduleSize >= 8, "modules of $moduleSize px")
            // Quiet zone of at least 4 modules on the left.
            val firstDark = (0 until img.width).first { x -> img.getRGB(x, img.height / 2) and 0xFFFFFF == 0 }
            assertTrue(firstDark >= 4 * moduleSize, "quiet zone of $firstDark px")
        } finally {
            Files.delete(f)
        }
    }
}
