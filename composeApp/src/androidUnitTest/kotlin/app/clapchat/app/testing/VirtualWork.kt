package app.clapchat.app.testing

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler

/**
 * The app's background work (saves, polls, exports) on a clock the test drives. Waiting for it never
 * depends on how busy the machine is: the test runs what is due, lets the UI settle, and moves virtual
 * time forward, so a delay of seconds costs no real time and a slow CPU changes nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VirtualWork(private val rule: ComposeContentTestRule) {
    private val scheduler = TestCoroutineScheduler()
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(scheduler)

    /** Runs the work that is due now and the recompositions it causes, until the UI is idle. */
    fun settle() {
        rule.waitForIdle()
        scheduler.runCurrent()
        rule.waitForIdle()
        scheduler.runCurrent()
    }

    /** Moves virtual time forward by [ms], settling after every step. */
    fun elapse(ms: Long, stepMs: Long = STEP_MS) {
        var left = ms
        while (left > 0) {
            val step = minOf(stepMs, left)
            scheduler.advanceTimeBy(step)
            settle()
            left -= step
        }
    }

    /** Lets virtual time pass until [condition] holds; fails if it does not within [budgetMs] of virtual time. */
    fun awaitUntil(budgetMs: Long = BUDGET_MS, what: String = "the condition", condition: () -> Boolean) {
        settle()
        var spent = 0L
        while (!runCatching(condition).getOrDefault(false)) {
            if (spent >= budgetMs) throw AssertionError("$what still false after $budgetMs ms of virtual time")
            elapse(STEP_MS)
            spent += STEP_MS
        }
    }

    private companion object {
        const val STEP_MS = 100L
        const val BUDGET_MS = 60_000L
    }
}
