package app.clapchat.server

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Deletes from the shared [mediaDir] the files of the assets recorded in [assetsDir], a test's own. The folder is a
 * live server's too: someone else's upload may land in it while the test runs, so what is new is not what is ours.
 */
fun deleteOwnMedia(assetsDir: Path, mediaDir: Path) {
    val own = Files.list(assetsDir).use { s -> s.filter { it.name.endsWith(".json") }.map { it.nameWithoutExtension }.toList() }
    Files.list(mediaDir).use { it.toList() }.filter { f -> own.any { f.name.startsWith("$it.") } }.forEach(Files::delete)
}

class OwnMediaCleanupTest {
    @Test fun onlyTheTestsOwnFilesGoNotAnUploadThatArrivedMeanwhile() {
        val dir = Files.createTempDirectory("clapchat-cleanup")
        val assets = dir.resolve("assets").createDirectories(); val media = dir.resolve("media").createDirectories()
        assets.resolve("e2e-1.json").writeText("{}")
        listOf("e2e-1.mp4", "e2e-1.audio.m4a", "e2e-12.mp4", "someone.mp4").forEach { media.resolve(it).writeText("x") }
        deleteOwnMedia(assets, media)
        assertEquals(listOf("e2e-12.mp4", "someone.mp4"), Files.list(media).use { s -> s.map { it.name }.sorted().toList() })
        dir.toFile().deleteRecursively()
    }
}
