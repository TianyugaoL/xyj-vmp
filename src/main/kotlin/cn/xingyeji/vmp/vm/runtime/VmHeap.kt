package cn.xingyeji.vmp.vm.runtime

import java.util.BitSet

/** A handle is valid only in this session. Freed handles are never reused. */
internal class VmHeap(private val capacity: Int, firstHandle: Int = 1, private val adaptive: Boolean = false) {
    private val initialThreshold = if (adaptive) minOf(capacity, 65_536) else capacity
    private var threshold = initialThreshold
    init { require(firstHandle > 0) }

    // Open-addressing table indexed by positive handle. 0 = empty, -1 = tombstone.
    private var keys = IntArray(INITIAL_SLOTS)
    private var values = arrayOfNulls<IntArray>(INITIAL_SLOTS)
    private var edges = arrayOfNulls<BitSet>(INITIAL_SLOTS)
    private var sites = IntArray(INITIAL_SLOTS) { -1 }
    private var liveCount = 0
    private var occupiedCount = 0

    // Keep repeated accesses unboxed and skip hashing when hitting the same handle.
    private var cachedHandle = 0
    private var cachedSlot = -1
    private var cachedArray: IntArray? = null

    internal class Counters {
        var allocatedSlots = 0L
        var collections = 0L
        var reclaimedSlots = 0L
        var liveObjectsPeak = 0
        var collectionNs = 0L
    }

    var counters: Counters? = null
    var allocationPc: (() -> Int)? = null
    var collect: (() -> Unit)? = null
    private var nextHandle = firstHandle.toLong()
    var used = 0
        private set
    var peak = 0
        private set

    private fun hash(handle: Int) = (handle * -0x61c88647) and (keys.size - 1)

    private fun findSlot(handle: Int): Int {
        if (handle <= 0) return -1
        if (handle == cachedHandle && cachedSlot >= 0) return cachedSlot
        val mask = keys.size - 1
        var slot = hash(handle)
        while (true) {
            val key = keys[slot]
            if (key == handle) {
                cachedHandle = handle
                cachedSlot = slot
                cachedArray = values[slot]
                return slot
            }
            if (key == 0) return -1
            slot = (slot + 1) and mask
        }
    }

    private fun putSlot(handle: Int, data: IntArray, site: Int): Int {
        if (occupiedCount * 4 >= keys.size * 3) {
            val target = if (liveCount * 2 < keys.size) keys.size else Math.multiplyExact(keys.size, 2)
            rehash(target)
        }
        val mask = keys.size - 1
        var slot = hash(handle)
        var tombstone = -1
        while (true) {
            val key = keys[slot]
            if (key == 0) {
                val target = if (tombstone >= 0) tombstone else slot
                if (tombstone < 0) occupiedCount++
                keys[target] = handle
                values[target] = data
                edges[target] = null
                sites[target] = site
                liveCount++
                cachedHandle = handle
                cachedSlot = target
                cachedArray = data
                return target
            }
            if (key == TOMBSTONE && tombstone < 0) tombstone = slot
            slot = (slot + 1) and mask
        }
    }

    private fun removeSlot(slot: Int) {
        val handle = keys[slot]
        val data = values[slot]!!
        // Linear probing only needs tombstones before another occupied slot.
        // Trim the end of the cluster without moving any marked or pending slots.
        val mask = keys.size - 1
        if (keys[(slot + 1) and mask] == 0) {
            var tail = slot
            do {
                keys[tail] = 0
                occupiedCount--
                tail = (tail - 1) and mask
            } while (keys[tail] == TOMBSTONE)
        } else {
            keys[slot] = TOMBSTONE
        }
        values[slot] = null
        edges[slot] = null
        sites[slot] = -1
        liveCount--
        if (handle == cachedHandle) {
            cachedHandle = 0
            cachedSlot = -1
            cachedArray = null
        }
        used -= data.size + 1
    }

    private fun rehash(newSize: Int) {
        val oldKeys = keys
        val oldValues = values
        val oldEdges = edges
        val oldSites = sites
        keys = IntArray(newSize)
        values = arrayOfNulls(newSize)
        edges = arrayOfNulls(newSize)
        sites = IntArray(newSize) { -1 }
        val mask = newSize - 1
        var placed = 0
        for (i in oldKeys.indices) {
            val key = oldKeys[i]
            if (key <= 0) continue
            var slot = (key * -0x61c88647) and mask
            while (keys[slot] != 0) slot = (slot + 1) and mask
            keys[slot] = key
            values[slot] = oldValues[i]
            edges[slot] = oldEdges[i]
            sites[slot] = oldSites[i]
            placed++
        }
        liveCount = placed
        occupiedCount = placed
        cachedHandle = 0
        cachedSlot = -1
        cachedArray = null
    }

    fun allocationSites(): Map<Int, Int> {
        val result = sortedMapOf<Int, Int>()
        for (i in keys.indices) {
            val key = keys[i]
            if (key > 0 && sites[i] >= 0) result[key] = sites[i]
        }
        return result
    }

    fun allocate(length: Int): Int {
        require(length >= 0) { "Negative array length $length" }
        // Charge one cell for the header, including for empty arrays. Avoid length + 1 overflow.
        check(nextHandle <= Int.MAX_VALUE) { "Array handle space exhausted" }
        if (length >= threshold - used && length < capacity && collect != null) {
            val metrics = counters
            val before = used
            val start = if (metrics != null) System.nanoTime() else 0L
            collect?.invoke()
            if (metrics != null) {
                metrics.collectionNs += System.nanoTime() - start
                metrics.collections++
                metrics.reclaimedSlots += before - used
                metrics.liveObjectsPeak = maxOf(metrics.liveObjectsPeak, liveCount)
            }
            if (adaptive) {
                // Use headroom as a collection hint. The JVM may still reclaim dead objects.
                val runtime = Runtime.getRuntime()
                val available = maxOf(0L, runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory())
                val required = used.toLong() + length + 1
                val growth = minOf(required, available / 2 / Int.SIZE_BYTES)
                threshold = (required + growth).coerceIn(initialThreshold.toLong(), capacity.toLong()).toInt()
            }
        }
        if (length >= capacity - used) throw VmLimitExceeded(
            "Heap limit: length=$length used=$used capacity=$capacity", "--heap-size", "heap", "slots",
            used.toLong(), length + 1L, capacity.toLong()
        )
        val handle = (nextHandle++).toInt()
        // Empty arrays share no writable cells. Each still has its own handle and header charge.
        val data = if (length == 0) EMPTY else IntArray(length)
        putSlot(handle, data, allocationPc?.invoke() ?: -1)
        used += length + 1
        counters?.let { it.allocatedSlots += length + 1 }
        peak = maxOf(peak, used)
        return handle
    }

    // A boxed Long occupies one reference slot; its two words never contain heap edges.
    fun box(value: Long): Int {
        val handle = allocate(2)
        val words = array(handle)
        words[0] = value.toInt()
        words[1] = (value shr 32).toInt()
        return handle
    }

    fun unbox(handle: Int): Long {
        val words = array(handle)
        require(words.size == 2) { "Invalid Long value" }
        return (words[1].toLong() shl 32) or (words[0].toLong() and 0xffffffffL)
    }

    fun free(handle: Int) {
        val slot = findSlot(handle)
        require(slot >= 0) { "Invalid array handle $handle" }
        removeSlot(slot)
        if (liveCount * 4 < keys.size && keys.size > INITIAL_SLOTS) rehash(maxOf(INITIAL_SLOTS, keys.size / 2))
    }

    fun array(handle: Int): IntArray {
        if (handle == cachedHandle) cachedArray?.let { return it }
        val slot = findSlot(handle)
        require(slot >= 0) { "Invalid array handle $handle" }
        return values[slot]!!
    }

    fun assertArrayEq(expected: Int, actual: Int) {
        val left = array(expected)
        val right = array(actual)
        check(left.size == right.size) { "Expected length ${left.size}, got ${right.size}" }
        val index = java.util.Arrays.mismatch(left, right)
        check(index < 0) { "Array index $index: expected ${left[index]}, got ${right[index]}" }
    }

    private fun checkedSlot(handle: Int, index: Int): Int {
        val slot = findSlot(handle)
        require(slot >= 0) { "Invalid array handle $handle" }
        val data = values[slot]!!
        require(index in data.indices) { "Array $handle: index $index outside length ${data.size}" }
        return slot
    }

    fun get(handle: Int, index: Int): Int {
        if (handle == cachedHandle) {
            cachedArray?.let { data ->
                require(index in data.indices) { "Array $handle: index $index outside length ${data.size}" }
                return data[index]
            }
        }
        return values[checkedSlot(handle, index)]!![index]
    }

    fun isReference(handle: Int, index: Int): Boolean {
        val slot = if (handle == cachedHandle && cachedSlot >= 0) cachedSlot else findSlot(handle)
        return slot >= 0 && edges[slot]?.get(index) == true
    }

    fun set(handle: Int, index: Int, value: Int, reference: Boolean = false) {
        val slot = if (handle == cachedHandle && cachedSlot >= 0) {
            val data = cachedArray!!
            require(index in data.indices) { "Array $handle: index $index outside length ${data.size}" }
            data[index] = value
            cachedSlot
        } else {
            val found = checkedSlot(handle, index)
            values[found]!![index] = value
            found
        }
        if (reference) {
            var refs = edges[slot]
            if (refs == null) {
                refs = BitSet()
                edges[slot] = refs
            }
            refs.set(index)
        } else {
            edges[slot]?.clear(index)
        }
    }

    // Mark on discovery so shared children and cycles never add duplicate work.
    // Slots remain stable until sweep finishes tracing and starts reclaiming.
    private val live = BitSet()
    private var pending = IntArray(0)
    private var pendingCount = 0

    fun mark(handle: Int) {
        val slot = findSlot(handle)
        if (slot < 0 || live[slot]) return
        live.set(slot)
        if (edges[slot]?.isEmpty != false) return
        if (pendingCount == pending.size) {
            pending = pending.copyOf(maxOf(INITIAL_SLOTS, pendingCount * 2))
        }
        pending[pendingCount++] = slot
    }

    fun sweep() {
        // With no marked roots there can be no pending children. Keep only small tables.
        if (live.isEmpty && keys.size <= RESET_LIMIT) {
            clear()
            return
        }
        while (pendingCount > 0) {
            val slot = pending[--pendingCount]
            val refs = edges[slot]!!
            val data = values[slot]!!
            var i = refs.nextSetBit(0)
            while (i >= 0) {
                mark(data[i])
                i = refs.nextSetBit(i + 1)
            }
        }
        // A small, busy table will usually need the same space on the next cycle.
        // Still shrink after a sparse cycle, or immediately for large tables.
        val keepSize = keys.size <= RESET_LIMIT && liveCount >= keys.size / 4
        for (slot in keys.indices) {
            if (keys[slot] > 0 && !live[slot]) removeSlot(slot)
        }
        live.clear()
        val minimum = if (keepSize) keys.size else minOf(keys.size, INITIAL_SLOTS * 2)
        if (occupiedCount * 4 >= keys.size * 3 || (liveCount * 4 < keys.size && keys.size > minimum)) {
            var target = minimum
            while (target < liveCount * 2) target = Math.multiplyExact(target, 2)
            rehash(target)
            if (pending.size > target) pending = IntArray(0)
        }
    }

    fun clear() {
        keys.fill(0)
        values.fill(null)
        edges.fill(null)
        sites.fill(-1)
        liveCount = 0
        occupiedCount = 0
        cachedHandle = 0
        cachedSlot = -1
        cachedArray = null
        used = 0
    }

    fun slice(handle: Int, start: Int, end: Int): Int {
        val source = array(handle)
        require(start >= 0 && start <= end && end <= source.size) {
            "Slice [$start, $end) outside length ${source.size}"
        }
        // Allocation may collect and rehash the table. Keep the source rooted on
        // the operand stack and look up slots only after allocation.
        val result = allocate(end - start)
        source.copyInto(array(result), 0, start, end)
        edges[findSlot(handle)]?.let { refs ->
            if (!refs.isEmpty) edges[findSlot(result)] = refs.get(start, end)
        }
        return result
    }

    fun concat(left: Int, right: Int): Int {
        val a = array(left)
        val b = array(right)
        val result = allocate(Math.addExact(a.size, b.size))
        val data = array(result)
        a.copyInto(data)
        b.copyInto(data, a.size)
        return result
    }

    fun fromText(line: String): Int {
        val handle = allocate(line.codePointCount(0, line.length))
        val data = array(handle)
        var offset = 0
        for (i in data.indices) {
            val cp = line.codePointAt(offset)
            data[i] = cp
            offset += Character.charCount(cp)
        }
        return handle
    }

    fun asText(handle: Int): String {
        val data = array(handle)
        for ((index, cp) in data.withIndex()) {
            require(Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) {
                "Array $handle: invalid Unicode value $cp at index $index"
            }
        }
        return String(data, 0, data.size)
    }

    private companion object {
        val EMPTY = IntArray(0)
        const val RESET_LIMIT = 256
        const val INITIAL_SLOTS = 16
        const val TOMBSTONE = -1
    }
}
