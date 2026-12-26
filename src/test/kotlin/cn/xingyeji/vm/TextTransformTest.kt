package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import kotlin.test.*

class TextTransformTest {
    private val vm = VmMachine(30_000)

    private fun compile(body: String, optimize: Boolean) =
        VmCompiler(optimize).compile("""import "std:text"; fun main(){ $body }""")

    @Test fun copyIntoHandlesOverlapInBothDirections() {
        val body = """
            using data = "ABCDE";
            assert(copyInto(data, 1, data, 0, 4) == data);
            writeln(data);
            copyInto(data, 0, data, 1, 5);
            copyInto(data, 5, data, 0, 0);
            writeln(data);
            return;
        """
        for (mode in listOf(true, false)) {
            val output = mutableListOf<String>()
            val session = vm.debug(compile(body, mode), environment = VmEnvironment(6, writeLine = { output.add(it) }))
            assertEquals(0, session.finish())
            assertEquals(listOf("AABCD", "ABCDD"), output)
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun replacementMatchesOncePerNonOverlappingPart() {
        val body = """
            using text = arg(0);
            using part = arg(1);
            using replacement = arg(2);
            using result = replaceAll(text, part, replacement);
            writeln(result);
            if (len(result) > 0) { result[0] = -1; }
            writeln(text);
            return countMatches(text, part);
        """
        val data = listOf(
            listOf("aaaaa", "aa", "X"), listOf("🌍a🌍a", "🌍a", "ab🌍"), listOf("a", "a", "aaa"),
            listOf("", "x", "z"), listOf("hello", "l", ""), listOf("a", "ab", "c")
        )
        for (mode in listOf(true, false)) {
            val program = compile(body, mode)
            for (args in data) {
                val (text, part, replacement) = args
                val output = mutableListOf<String>()
                val env = VmEnvironment(args, heapSize = 32, writeLine = { output.add(it) })
                val session = vm.debug(program, environment = env)
                assertEquals(text.split(part).size - 1, session.finish())
                assertEquals(listOf(text.replace(part, replacement), text), output)
                assertEquals(0, session.stats().heapUsed)
            }
        }
    }

    @Test fun compareRepeatAndOffsetsUseCodePoints() {
        val body = """
            using text = "🌍a🌍";
            using part = "🌍";
            using empty = "";
            assert(findFrom(text, part, 1) == 2 && findFrom(text, empty, 3) == 3);
            assert(compareText(text, text) == 0 && compareText(part, text) == -1);
            assert(compareText(text, part) == 1 && compareText(part, empty) == 1);
            using smaller = "中";
            assert(compareText(smaller, part) == -1);
            using none = repeatText(text, 0);
            using alsoEmpty = repeatText(empty, 2147483647);
            assert(len(none) == 0 && len(alsoEmpty) == 0);
            using twice = repeatText(text, 2);
            return len(twice);
        """
        for (mode in listOf(true, false)) {
            val session = vm.debug(compile(body, mode))
            assertEquals(6, session.finish())
            assertEquals(0, session.stats().heapUsed)
        }
    }

    @Test fun invalidRangesAndSizeOverflowFailBeforeWriting() {
        for (call in listOf(
            "copyInto(x,1,x,0,2)", "copyInto(x,0,x,2,1)", "findFrom(x,x,3)", "countMatches(x,empty)",
            "replaceAll(x,empty,x)", "repeatText(x,-1)", "repeatText(x,2147483647)"
        )) {
            val program = compile("""using x = "ab"; using empty = ""; $call; return;""", true)
            val session = vm.debug(program)
            assertFailsWith<IllegalStateException> { session.finish() }
            assertEquals(VmCode.ASSERT, session.snapshot().instruction)
            assertContentEquals(intArrayOf(97, 98), session.inspectArray(1))
            assertEquals(4, session.stats().heapUsed)
        }
    }
}
