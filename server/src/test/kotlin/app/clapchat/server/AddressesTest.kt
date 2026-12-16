package app.clapchat.server

import app.clapchat.shared.api.Pairing
import app.clapchat.shared.api.ClapchatClient
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AddressesTest {
    @Test fun publicUrlsComeFromTheEnvironmentInOrder() {
        val c = Config.fromEnv(mapOf(
            "CLAPCHAT_PUBLIC_URL" to "http://192.168.1.10:8790/",
            "CLAPCHAT_PUBLIC_URLS" to "http://box.tailnet.ts.net:8790, http://100.70.0.1:8790,http://192.168.1.10:8790",
        ))
        assertEquals(listOf("http://192.168.1.10:8790", "http://box.tailnet.ts.net:8790", "http://100.70.0.1:8790"), c.publicUrls)
        assertEquals("http://192.168.1.10:8790", c.publicUrl)
        assertEquals(false, c.detectAddresses)
    }

    @Test fun detectedAddressesAreAddedOnlyWhenAsked() {
        val base = Config(publicUrls = listOf("https://edit.example.org"))
        assertEquals(listOf("https://edit.example.org"), ServerAddresses.all(base) { listOf("http://10.0.0.5:8790") })
        assertEquals(listOf("https://edit.example.org", "http://10.0.0.5:8790"), ServerAddresses.all(base.copy(detectAddresses = true)) { listOf("http://10.0.0.5:8790") })
        assertTrue(ServerAddresses.isVpn("100.64.12.34"))
        assertTrue(!ServerAddresses.isVpn("100.20.1.1"))
        // Whatever this machine has, detection only returns home or VPN addresses with the port.
        assertTrue(ServerAddresses.detect(8790).all { it.startsWith("http://") && it.endsWith(":8790") })
    }

    @Test fun infoListsTheAddressesSoPairedPhonesLearnNewOnes() {
        val dir = Files.createTempDirectory("clapchat-addr")
        val urls = listOf("http://192.168.1.10:8790", "http://100.70.0.1:8790")
        val services = Services(Config(dataDir = dir, backend = "none", publicUrls = urls), "t", FakeBackend(ByteArray(1)))
        testApplication {
            application { clapchat(services) }
            val api = ClapchatClient("http://localhost", "t") { cfg -> createClient { cfg(this) } }
            assertEquals(urls, api.info().addresses)
            assertTrue(api.health())
        }
        dir.toFile().deleteRecursively()
    }

    @Test fun pairingPngIsAReadableImage() {
        val f = Files.createTempFile("pair", ".png")
        qrPng(Pairing(listOf("http://192.168.1.10:8790", "http://100.70.0.1:8790"), "x".repeat(43)).toUri(), f)
        val img = ImageIO.read(f.toFile())
        assertTrue(img.width >= 200 && img.width == img.height)
        Files.delete(f)
    }
}
