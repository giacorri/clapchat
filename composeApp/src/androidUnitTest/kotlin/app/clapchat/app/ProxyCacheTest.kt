package app.clapchat.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProxyCacheTest {
    private val gb = 1L shl 30

    @Test fun CC_GEST_07_thePreviewsTakeAShareOfTheFreeSpaceNotAFixedGigabyte() {
        assertEquals(16 * gb, ProxyCache.share(64 * gb, 0), "a long project fits on an empty phone")
        assertTrue(ProxyCache.share(gb, 0) < gb / 2, "a full phone keeps its space")
        assertEquals(ProxyCache.share(20 * gb, 0), ProxyCache.share(15 * gb, 5 * gb), "what is kept already does not shrink the share")
    }
}
