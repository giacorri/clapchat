package app.clapchat.app.ui

import app.clapchat.shared.model.Crop
import kotlin.test.Test
import kotlin.test.assertEquals

class SubjectPickTest {
    private val box = Crop(0.4, 0.4, 0.6, 0.6)

    @Test fun CC_AI_07_aFingerTakesTheNearestCornerTheBoxOrNothing() {
        fun at(u: Double, v: Double) = grabSubject(box, u, v, 1000.0, 1000.0, 50.0)
        assertEquals(Grab.TL, at(0.38, 0.41))
        assertEquals(Grab.BR, at(0.61, 0.62))
        assertEquals(Grab.Move, at(0.5, 0.5))
        assertEquals(Grab.None, at(0.8, 0.5))
        // A box smaller than a finger can still be moved by its middle.
        assertEquals(Grab.Move, grabSubject(Crop(0.48, 0.48, 0.52, 0.52), 0.5, 0.5, 1000.0, 1000.0, 50.0))
    }

    @Test fun CC_AI_07_aTapCentresTheBoxWithinThePicture() {
        val moved = centredOn(box, 0.95, 0.3)
        assertEquals(1.0, moved.right, 1e-9)
        assertEquals(0.3, (moved.top + moved.bottom) / 2, 1e-9)
        assertEquals(box.width, moved.width, 1e-9)
    }
}
