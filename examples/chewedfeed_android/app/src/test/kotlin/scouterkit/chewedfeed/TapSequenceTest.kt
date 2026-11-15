package scouterkit.chewedfeed

import org.junit.Assert.assertEquals
import org.junit.Test
import scouterkit.chewedfeed.bluetooth.Cancellable
import scouterkit.chewedfeed.bluetooth.Scheduler
import scouterkit.chewedfeed.dashboard.Navigation
import scouterkit.chewedfeed.dashboard.Page
import scouterkit.chewedfeed.dashboard.View

class TapSequenceTest {
    private class Clock : Scheduler {
        data class Task(val at: Long, val run: () -> Unit, var cancelled: Boolean = false)
        var now = 0L
        val tasks = mutableListOf<Task>()
        override fun post(task: () -> Unit) { postDelayed(0, task) }
        override fun postDelayed(ms: Long, task: () -> Unit): Cancellable {
            val t = Task(now + ms, task)
            tasks += t
            return object : Cancellable { override fun cancel() { t.cancelled = true } }
        }
        fun advance(ms: Long) {
            val until = now + ms
            while (true) {
                val next = tasks.filter { !it.cancelled && it.at <= until }.minByOrNull { it.at } ?: break
                tasks.remove(next)
                now = next.at
                next.run()
            }
            now = until
        }
    }

    @Test
    fun singleDoubleAndTripleProduceOnlyOneArmGesture() {
        for (arm in 0..1) for (count in 1..3) {
            val clock = Clock()
            val events = mutableListOf<Pair<Int, Int>>()
            val taps = TapSequence(clock, 300) { a, n -> events += a to n }
            repeat(count) { taps.down(arm); taps.tap(arm); clock.advance(80) }
            if (count < 3) assertEquals(emptyList<Pair<Int, Int>>(), events)
            clock.advance(300)
            assertEquals(listOf(arm to count), events)
        }
    }

    @Test
    fun secondFingerDownPreventsPrematureSingleAndCancellationDropsEverything() {
        val clock = Clock()
        val events = mutableListOf<Pair<Int, Int>>()
        val taps = TapSequence(clock, 300) { a, n -> events += a to n }
        taps.tap(1)
        clock.advance(200)
        taps.down(1)
        clock.advance(200)
        assertEquals(emptyList<Pair<Int, Int>>(), events)
        taps.tap(1)
        clock.advance(300)
        assertEquals(listOf(1 to 2), events)
        taps.tap(0)
        taps.tap(1)
        taps.cancel()
        clock.advance(1000)
        assertEquals(listOf(1 to 2), events)
    }

    @Test
    fun sidesAreIndependentAndUseTheArmsNavigationMapping() {
        val clock = Clock()
        val pages = listOf(Page("one"), Page("two"), Page("three"))
        val nav = Navigation(pages, pages, pages)
        val taps = TapSequence(clock, 300) { arm, n -> nav.touch(n, arm == 0) }
        taps.tap(1)
        clock.advance(300)
        assertEquals("two", nav.page.id)
        taps.tap(0)
        clock.advance(300)
        assertEquals("one", nav.page.id)
        repeat(2) { taps.tap(1) }
        clock.advance(300)
        assertEquals(View.AI, nav.selected)
        repeat(2) { taps.tap(0) }
        clock.advance(300)
        assertEquals(View.SITES, nav.selected)
        repeat(3) { taps.tap(1) }
        assertEquals(true, nav.paused)
        repeat(3) { taps.tap(0) }
        assertEquals(true, nav.paused)
        repeat(3) { taps.tap(1) }
        assertEquals(false, nav.paused)
        taps.tap(0)
        taps.tap(1)
        clock.advance(300)
        assertEquals("one", nav.page.id)
    }
}
