package cn.xingyeji.vmp.vm.runtime

class VmEnvironment(
    arguments: List<String>,
    val heapSize: Int = 65_536,
    val readLine: () -> String? = { null },
    val writeLine: (String) -> Unit = {}
) {
    // Preserve the original constructor and trailing writeLine lambda for existing callers.
    @JvmOverloads
    constructor(
        heapSize: Int = 65_536,
        readLine: () -> String? = { null },
        writeLine: (String) -> Unit = {}
    ) : this(emptyList(), heapSize, readLine, writeLine)

    internal companion object {
        // Reserve half of the JVM heap for object headers, maps, code, frames and the host.
        fun automaticHeapSize(maxBytes: Long = Runtime.getRuntime().maxMemory()): Int =
            (maxBytes / 2 / Int.SIZE_BYTES).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    internal var detailedStats = false
    /** Active time budget copied into each new session. Null disables timeouts. */
    var timeoutMs: Int? = null
        set(value) {
            require(value == null || value > 0) { "timeoutMs must be positive" }
            field = value
        }
    internal var nanoTime: () -> Long = System::nanoTime
    internal var adaptiveHeap = false
    internal val arguments = arguments.toList()

    init {
        require(heapSize > 0) { "heapSize must be positive" }
    }
}
