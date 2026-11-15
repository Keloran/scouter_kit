package scouterkit.chewedfeed

import scouterkit.chewedfeed.bluetooth.Cancellable
import scouterkit.chewedfeed.bluetooth.Scheduler

// Each arm's taps are classified independently. Singles and doubles wait for a possible next tap.
internal class TapSequence(private val scheduler: Scheduler, private val timeoutMs: Long,
                           private val gesture: (arm: Int, taps: Int) -> Unit) {
    private val counts = IntArray(2)
    private val pending = arrayOfNulls<Cancellable>(2)

    // A next tap has begun before the deadline: do not emit while that finger is still down.
    fun down(arm: Int) {
        if (arm in 0..1) pending[arm]?.cancel()
    }

    fun tap(arm: Int) {
        if (arm !in 0..1) return
        pending[arm]?.cancel()
        counts[arm]++
        if (counts[arm] == 3) emit(arm)
        else pending[arm] = scheduler.postDelayed(timeoutMs) { emit(arm) }
    }

    private fun emit(arm: Int) {
        val taps = counts[arm]
        counts[arm] = 0
        pending[arm] = null
        if (taps > 0) gesture(arm, taps)
    }

    fun cancel() {
        for (arm in 0..1) {
            pending[arm]?.cancel()
            pending[arm] = null
            counts[arm] = 0
        }
    }
}
