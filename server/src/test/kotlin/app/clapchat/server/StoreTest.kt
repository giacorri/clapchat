package app.clapchat.server

import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StoreTest {
    private val dir: Path = Files.createTempDirectory("clapchat-store")
    private val store = Store(Config(dataDir = dir, backend = "none"))

    @AfterTest fun cleanUp() { dir.toFile().deleteRecursively() }

    private fun addAsset(id: String): Path {
        store.saveAsset(AssetRecord(Asset(id, "$id.mp4", MediaKind.Video, 10, AssetState.Ready), "mp4"))
        store.original(store.asset(id)!!).writeText("video")
        store.assetCache(id).resolve("proxy.mp4").writeText("proxy")
        store.assetCache(id).resolve("thumbnail.jpg").writeText("thumb")
        return store.original(store.asset(id)!!)
    }

    private fun projectUsing(id: String, vararg assets: String) = Project(
        id = id, name = id, createdAt = 1, updatedAt = 1,
        tracks = listOf(Track("main", TrackKind.Video, assets.map { Clip("c-$id-$it", it, 0, 1_000_000) })),
        assets = assets.map { AssetRef(it, "$it.mp4", MediaKind.Video, 1_000_000) },
    )

    @Test fun deletingAProjectRemovesItsMediaProxiesAndExports() = runBlocking {
        val original = addAsset("a1")
        store.saveProject(projectUsing("p1", "a1"), 0)
        store.saveExport(ExportJob("e1", "p1", 1, ExportState.Done, 1.0, createdAt = 1))
        store.exportFile("e1").writeText("mp4")

        assertTrue(store.deleteProject("p1"))

        assertFalse(store.projectsDir.resolve("p1.json").exists())
        assertFalse(original.exists())
        assertFalse(store.assetCache("a1").resolve("proxy.mp4").exists())
        assertEquals(null, store.asset("a1"))
        assertEquals(null, store.export("e1"))
        assertFalse(store.exportFile("e1").exists())
    }

    @Test fun keepsMediaAnotherProjectStillUses() = runBlocking {
        val shared = addAsset("shared")
        val own = addAsset("own")
        store.saveProject(projectUsing("p1", "shared", "own"), 0)
        store.saveProject(projectUsing("p2", "shared"), 0)
        store.saveExport(ExportJob("e2", "p2", 1, ExportState.Done, 1.0, createdAt = 1))
        store.exportFile("e2").writeText("mp4")

        assertTrue(store.deleteProject("p1"))

        assertTrue(shared.exists())
        assertTrue(store.assetCache("shared").resolve("proxy.mp4").exists())
        assertEquals("shared", store.asset("shared")?.asset?.id)
        assertFalse(own.exists())
        assertTrue(store.exportFile("e2").exists())
    }

    @Test fun unknownOrUnsafeIdsDeleteNothing() = runBlocking {
        val original = addAsset("a1")
        store.saveProject(projectUsing("p1", "a1"), 0)

        assertFalse(store.deleteProject("missing"))
        assertFalse(store.deleteProject("../p1"))

        assertTrue(original.exists())
        assertTrue(store.projectsDir.resolve("p1.json").exists())
    }
}
