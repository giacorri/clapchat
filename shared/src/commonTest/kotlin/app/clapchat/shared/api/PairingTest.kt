package app.clapchat.shared.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairingTest {
    private val good = Pairing(listOf("http://192.168.1.10:8790", "https://edit.example.org"), "a".repeat(43))

    private fun problem(text: String): PairingProblem = assertIs<PairingRead.Bad>(Pairing.read(text)).problem

    @Test fun aValidCodeReadsTheSameFromTheScannerAndTheDeepLink() {
        assertEquals(PairingRead.Ok(good), Pairing.read(good.toUri()))
        assertEquals(good, Pairing.parse(good.toUri()))
    }

    @Test fun scannerNoiseAroundAValidCodeIsIgnored() {
        assertEquals(PairingRead.Ok(good), Pairing.read("  " + good.toUri() + "\n"))
        assertEquals(PairingRead.Ok(good), Pairing.read(good.toUri().replaceFirst("clapchat", "CLAPCHAT")))
    }

    @Test fun aCodeFromTheOldNameSaysToPrintANewOne() {
        val p = problem("remocut://pair?url=http%3A%2F%2F10.0.0.2%3A8790&token=abc")
        assertEquals(PairingProblem.OldCode, p)
        assertTrue("new" in p.message && "pair" in p.message)
    }

    @Test fun aWebAddressIsRecognisedAndOffered() {
        assertEquals(PairingProblem.WebAddress, problem("http://192.168.1.76:8790"))
        assertEquals(PairingProblem.WebAddress, problem("https://example.org/menu"))
    }

    @Test fun anythingElseIsNotAPairingCode() {
        assertEquals(PairingProblem.NotPairing, problem("hello"))
        assertEquals(PairingProblem.NotPairing, problem("WIFI:S:home;T:WPA;P:secret;;"))
        assertEquals(PairingProblem.Empty, problem("   "))
    }

    @Test fun aPairingCodeMissingAPartSaysWhichPart() {
        assertEquals(PairingProblem.NoToken, problem("clapchat://pair?url=http%3A%2F%2F10.0.0.2%3A8790"))
        assertEquals(PairingProblem.NoToken, problem("clapchat://pair?url=http%3A%2F%2F10.0.0.2%3A8790&token="))
        assertEquals(PairingProblem.NoAddress, problem("clapchat://pair?token=abc"))
        assertEquals(PairingProblem.NoAddress, problem("clapchat://pair?url=ftp%3A%2F%2Fx&token=abc"))
        assertNull(Pairing.parse("clapchat://pair?token=abc"))
    }

    @Test fun everyProblemTellsWhatToDo() {
        for (p in PairingProblem.entries) assertTrue(p.message.length in 40..240 && p.message.endsWith("."), p.name)
    }
}
