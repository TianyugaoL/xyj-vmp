package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.test.*

class HeapTest {
    private val vm = VmMachine(maxSteps = 10_000)
    private val assembler = VmAssembler()

    @Test fun deletingAcrossWrappedProbeChainsPreservesSurvivors() {
        // Handles 7, 23 and 39 hash to slot 15 in the initial 16-slot table.
        val heap = VmHeap(32, firstHandle = 7)
        val first = heap.allocate(1)
        repeat(15) { heap.free(heap.allocate(0)) }
        val second = heap.allocate(1)
        repeat(15) { heap.free(heap.allocate(0)) }
        val third = heap.allocate(1)
        heap.set(third, 0, 42)
        heap.free(first)
        heap.mark(second)
        heap.mark(third)
        heap.sweep()
        heap.free(second)
        assertFailsWith<IllegalArgumentException> { heap.array(first) }
        assertEquals(42, heap.get(third, 0))
        heap.free(third)
        repeat(64) { heap.free(heap.allocate(0)) }
        assertEquals(0, heap.used)
    }

    @Test fun emptyArraysKeepDistinctHandlesAndAccountingAcrossRootlessSweeps() {
        val heap = VmHeap(64)
        heap.collect = heap::sweep
        heap.allocationPc = { 42 }
        repeat(8) { round ->
            val first = heap.allocate(0)
            assertEquals(1 + round * 64, first)
            assertEquals(1, heap.used)
            assertEquals(mapOf(first to 42), heap.allocationSites())
            if (round > 0) assertFailsWith<IllegalArgumentException> { heap.array(first - 1) }
            repeat(63) { assertEquals(first + it + 1, heap.allocate(0)) }
            assertEquals(64, heap.used)
            assertEquals(64, heap.peak)
            assertTrue(heap.array(first).isEmpty())
        }
    }

    @Test fun freedCachedHandlesStayInvalidAcrossAllocations() {
        val heap = VmHeap(4)
        val other = heap.allocate(1)
        heap.set(other, 0, 42)
        repeat(300) {
            val handle = heap.allocate(1)
            heap.set(handle, 0, it)
            assertEquals(it, heap.get(handle, 0))
            heap.free(handle)
            assertFailsWith<IllegalArgumentException> { heap.get(handle, 0) }
            assertEquals(42, heap.get(other, 0))
        }
        assertEquals(2, heap.used)
    }

    @Test fun arrayIsSharedByFunctionsButPrivateToSession() {
        val program = VmBuilder().push(2).alloc().store(0)
            .load(0).call("update").ret()
            .label("update").enter(1).load(0).push(1).push(42).aset()
            .load(0).push(1).aget().ret().build()
        val first = vm.debug(program)
        val second = vm.debug(program)
        assertEquals(42, first.resume().result)
        val copy = first.inspectArray(1)
        assertContentEquals(intArrayOf(0, 42), copy)
        copy[1] = 9
        assertEquals(42, first.inspectArray(1)[1])
        assertFailsWith<IllegalArgumentException> { second.inspectArray(1) }
        assertEquals(1, first.stats().callPeak)
        assertEquals(3, first.stats().stackPeak)
    }

    @Test fun freeReclaimsCapacityWithoutReusingHandles() {
        val env = VmEnvironment(heapSize = 1)
        val program = VmBuilder().push(0).alloc().free().push(0).alloc().build()
        val session = vm.debug(program, environment = env)
        assertEquals(2, session.resume().result)
        assertEquals(VmStats(6, 1, 0, 1, 1), session.stats())
        assertFailsWith<IllegalArgumentException> { session.inspectArray(1) }
        assertTrue(session.inspectArray(2).isEmpty())
    }

    @Test fun invalidAccessLeavesStackAndMemoryUnchanged() {
        for (source in listOf(
            "PUSH 1\nALLOC\nPUSH -1\nAGET",
            "PUSH 1\nALLOC\nPUSH 1\nPUSH 9\nASET",
            "PUSH 1\nALLOC\nFREE\nPUSH 1\nLEN",
            "PUSH 1\nALLOC\nFREE\nPUSH 1\nFREE",
            "PUSH 0\nFREE", "PUSH -1\nALLOC",
            "PUSH 2147483647\nALLOC", "PUSH 1\nALLOC\nPUSH 0\nALLOC",
            "PUSH 1\nALLOC\nCALL f\nRET\nf: ENTER 0\nLEN"
        )) {
            val session = vm.debug(assembler.assemble(source), environment = VmEnvironment(heapSize = 2))
            assertFails { session.resume() }
            val state = session.snapshot()
            val stats = session.stats()
            assertFails { session.step() }
            assertEquals(state, session.snapshot())
            assertEquals(stats, session.stats())
            if (stats.heapUsed > 0) assertContentEquals(intArrayOf(0), session.inspectArray(1))
        }
    }

    @Test fun readFailureDoesNotSkipLines() {
        var reads = 0
        val env = VmEnvironment(heapSize = 2, readLine = { reads++; "ab" })
        val session = vm.debug(VmBuilder().readLine().build(), environment = env)
        repeat(2) { assertFailsWith<IllegalStateException> { session.step() } }
        assertEquals(1, reads)
        assertEquals(VmStats(0, 0, 0, 0, 0), session.stats())
    }

    @Test fun noOutputForInvalidUnicode() {
        val output = mutableListOf<String>()
        val env = VmEnvironment(writeLine = { output.add(it) })
        for (bad in listOf(-1, 0xD800, 0x110000)) {
            val program = VmBuilder().push(1).alloc().store(0)
                .load(0).push(0).push(bad).aset().load(0).writeLine().build()
            val session = vm.debug(program, environment = env)
            assertFailsWith<IllegalArgumentException> { session.resume() }
            assertEquals(listOf(1), session.snapshot().stack)
        }
        assertTrue(output.isEmpty())
    }

    @Test fun binaryAndTextRoundTripWithUnicode() {
        val source = File("src/test/fixtures/reverse.vmasm").readText()
        val binary = assembler.assemble(source).toByteArray()
        val listing = VmDisassembler().disassemble(VmProgram.fromByteArray(binary))
        val program = assembler.assemble(listing)
        assertContentEquals(binary, program.toByteArray())
        val input = ArrayDeque(listOf("你好🌍", "", "abc"))
        val output = mutableListOf<String>()
        val env = VmEnvironment(8, { input.removeFirstOrNull() }, { output.add(it) })
        val session = vm.debug(program, environment = env)
        assertEquals(3, session.resume().result)
        assertEquals(listOf("🌍好你", "", "cba"), output)
        assertEquals(8, session.stats().heapPeak)
        assertEquals(0, session.stats().heapUsed)
    }

    @Test fun numberOutputAndEof() {
        val program = VmBuilder().push(-17).printInt().readLine().build()
        val output = mutableListOf<String>()
        val env = VmEnvironment(writeLine = { output.add(it) })
        assertEquals(0, vm.run(program, environment = env))
        assertEquals(listOf("-17"), output)
    }
}
