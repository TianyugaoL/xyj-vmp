package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.*
import cn.xingyeji.vmp.vm.compiler.*
import cn.xingyeji.vmp.vm.model.*
import cn.xingyeji.vmp.vm.runtime.*
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class CsvTest {
    private val vm = VmMachine(maxSteps = 500_000)

    private fun checkRun(
        program: VmProgram, arguments: List<String>, input: List<String>, result: Int, output: List<String>,
        heap: Int = 512
    ) {
        val lines = ArrayDeque(input)
        val written = mutableListOf<String>()
        val env = VmEnvironment(arguments, heap, { lines.removeFirstOrNull() }, { written.add(it) })
        val session = vm.debug(program, environment = env)
        assertEquals(result, session.finish())
        assertEquals(output, written)
        assertEquals(0, session.stats().heapUsed)
    }

    @Test fun streamDistinguishesEmptyMalformedAndTruncatedRecordsFromEof() {
        val source = """
            import "std:csv";
            fun main() {
                let valid = 0;
                while (true) {
                    using row = csvRead() with freeParts;
                    if (!row) { break; }
                    if (len(row) == 0) { print(-1); continue; }
                    csvWrite(row);
                    valid++;
                }
                return valid;
            }
        """
        val lines = listOf("name,note", "a,\"line", "", "second", "last\",z", "bad\"x", "",
            "\"closed\"x", "ok,\"d\"\"e\"", "\"truncated", "more")
        val expected = listOf("name,note", "a,\"line\n\nsecond\nlast\",z", "-1", "", "-1", "ok,\"d\"\"e\"", "-1")
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile(source)
            checkRun(program, emptyList(), lines, 4, expected, 128)
            checkRun(program, emptyList(), emptyList(), 0, emptyList(), 1)
            val repeated = List(30) { listOf("\"a", "b\",c", "\"x", "y\"bad") }.flatten()
            checkRun(program, emptyList(), repeated, 30, List(30) { listOf("\"a\nb\",c", "-1") }.flatten(), 48)
        }
    }

    @Test fun quotedInputRoundTripsToMinimalEscaping() {
        val source = """
            import "std:csv";
            fun main() {
                using text = arg(0);
                assert(csvValid(text));
                using row = csvParse(text) with freeParts;
                for (const i, field in row) {
                    using expected = arg(i + 1);
                    assertArrayEq(expected, field);
                }
                csvWrite(row);
                return len(row);
            }
        """
        val random = Random(812)
        val alphabet = listOf("a", " ", ",", "\"", "\n", "\r", "中", "🌍")
        fun quote(field: String) = "\"" + field.replace("\"", "\"\"") + "\""
        val programs = listOf(false, true).map { VmCompiler(it).compile(source) }
        repeat(40) {
            val fields = List(random.nextInt(1, 7)) {
                List(random.nextInt(0, 11)) { alphabet.random(random) }.joinToString("")
            }
            val record = fields.joinToString(",", transform = ::quote)
            val expected = fields.joinToString(",") { field ->
                if (field.any { it in ",\"\r\n" }) quote(field) else field
            }
            for (program in programs) {
                checkRun(program, listOf(record) + fields, emptyList(), fields.size, listOf(expected))
            }
        }
    }

    @Test fun selectReordersRepeatsAndBorrowsFieldsFromTheFirstMatchingColumn() {
        val input = listOf("城市,数量,城市", "北京,3,ignored", "\"北,京\",5,x", "wrong,width",
            "x\"y,1,z", "\"多", "行\",7,ok")
        val expected = listOf("数量,城市,城市", "3,北京,北京", "5,\"北,京\",\"北,京\"", "7,\"多\n行\",\"多\n行\"")
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile(File("src/test/fixtures/csv-select.xyj"))
            checkRun(program, listOf("数量", "城市", "城市"), input, 3, expected)
            checkRun(program, listOf("缺失"), input, -1, emptyList())
            checkRun(program, listOf("城市"), listOf("bad\"header"), -1, emptyList())
        }
    }

    @Test fun sumGroupsValidNumbersInInputOrderAcrossTableGrowth() {
        val input = listOf("城市,数量", "空,NaN", "北京,3", "\"北,京\", +5 ", "北京,-1", "bad",
            "🌍,2147483648", ",0", "FB,12", "Ea,31", "FB,-2", "北京,4,0", "空,5")
        val expected = listOf("城市,数量", "北京,2", "\"北,京\",5", ",0", "FB,10", "Ea,31", "空,5")
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile(File("src/test/fixtures/csv-sum.xyj"))
            checkRun(program, listOf("城市", "数量"), input, 6, expected)
            checkRun(program, listOf("城市", "缺失"), input, -1, emptyList())
            checkRun(program, listOf("城市", "数量"), emptyList(), -1, emptyList())
        }
    }
}
