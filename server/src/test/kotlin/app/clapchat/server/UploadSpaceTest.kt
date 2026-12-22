package app.clapchat.server

import app.clapchat.shared.api.CreateUpload
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UploadSpaceTest {
    private val dir: Path = Files.createTempDirectory("clapchat-space")

    @AfterTest fun cleanUp() { dir.toFile().deleteRecursively() }

    @Test fun anUploadIsTakenWhenItFitsWithTheReserveLeftFree() {
        val gb = 1_000_000_000L
        fun service(c: Config, free: Long) = AssetService(c, Store(c), Media(c), freeBytes = { free })
        fun file(id: String, size: Long) = CreateUpload(id, "$id.mp4", size, "video/mp4")
        val open = Config(dataDir = dir.resolve("u"), backend = "none", diskReserveBytes = 2 * gb)
        val roomy = service(open, 30 * gb)
        roomy.create(file("a", 20 * gb))
        val full = assertFailsWith<ApiFailure> { roomy.create(file("b", 10 * gb)) }
        assertEquals("Not enough space on the server for b.mp4 (10.0 GB): free 2.0 GB more and try again.", full.message, "the upload under way counts")
        assertTrue(full.status in 400..499 && full.status != 409, "the phone must not try again on its own")
        assertEquals(0, roomy.create(file("a", 20 * gb)).offset, "one already accepted goes on")

        val capped = assertFailsWith<ApiFailure> { service(open.copy(maxUploadBytes = gb), 900 * gb).create(file("c", 3 * gb)) }
        assertTrue("up to 1.0 GB" in capped.message!!, capped.message)
    }
}
