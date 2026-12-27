package cn.xingyeji.vmp.vm.runtime

/** One budget per session. Debugger command waits occur outside start/pause pairs. */
internal class ExecutionTimer(private val millis: Int, private val clock: () -> Long) {
    private var remaining = millis * 1_000_000L
    private var started = 0L
    private var nextPoll = 0L

    fun start() {
        started = clock()
        nextPoll = 0L
    }

    fun pause() {
        remaining -= clock() - started
    }

    fun checkTime(steps: Long) {
        if (steps < nextPoll) return
        check(clock() - started < remaining) { "Execution timeout: limitMs=$millis" }
        // A fused dispatch may advance by up to five instructions.
        nextPoll = steps + 256
    }
}
