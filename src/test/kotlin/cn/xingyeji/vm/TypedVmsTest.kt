package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.VmAssembler
import cn.xingyeji.vmp.vm.assembly.VmDisassembler
import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class TypedVmsTest {
    @Test fun kotlinFunctionTypesSupportMultipleParametersAndGenericFunctions() {
        verify("""
            fun <T, R> apply(value: T, f: (T) -> R): R = f(value)
            fun main() {
                val zero: () -> Int = { -> 0 }
                val add: (Int, Int) -> Int = { a, b -> a + b }
                return apply(21) { add(it, it) + zero() }
            }
        """, 42)
        for (source in listOf(
            "fun <T first(x: T) = x",
            "fun <T> first<T>(x: T) = x",
            "fun main() { val f: (Int) -> Bool = { it + 1 } }"
        )) assertFailsWith<IllegalArgumentException> { VmCompiler().compile(source) }
    }

    @Test fun templatesPreserveLiteralDollarsAndEvaluateEachExpressionInOrder() {
        verify("""
            var count = 0
            fun next() {
                count++
                return count
            }
            fun main() {
                val text = "Hi🌍"
                assertEq(f"§text: §{text.length}", "Hi🌍: 3")
                assertEq(f"§{next()}§{next()}", "12")
                assertEq(f"§{true} §{false} §{-1.5}", "true false -1.5")
                assertEq(f"§{-2147483648}/§{4000000000L}", "-2147483648/4000000000")
                assertEq(f"§{if (true) "yes" else "no"}", "yes")
                assertEq(f"§{tabulate(3) { it * 2 }[2]}", "4")
                assertEq("\§text", "\§text")
                assertEq(f"", "")
                return count + 40
            }
        """.replace('§', '$'), 42, 100)
    }

    @Test fun textConversionFaultLeavesTheOperandAndCountersIntact() {
        val code = VmAssembler().assemble("PUSH 1234\nI2TEXT\nLEN\nRET")
        val normal = vm.debug(code, environment = VmEnvironment(4))
        val debug = vm.debug(code, environment = VmEnvironment(4))
        assertFailsWith<IllegalStateException> { normal.finish() }
        assertFailsWith<IllegalStateException> { debug.resume() }
        assertEquals(listOf(1234), normal.snapshot().stack)
        assertEquals(normal.snapshot(), debug.snapshot())
        assertEquals(normal.stats(), debug.stats())
    }

    private val vm = VmMachine(100_000, 512, 64)

    private fun verify(source: String, expected: Int, size: Int = 64) {
        for (optimize in listOf(false, true)) {
            val code = VmCompiler(optimize).compile(source)
            val program = VmProgram.fromByteArray(code.toByteArray())
            assertEquals(code.words, VmAssembler().assemble(VmDisassembler().disassemble(code)).words)
            val normal = vm.debug(program, environment = VmEnvironment(size))
            val debug = vm.debug(code, environment = VmEnvironment(size))
            assertEquals(expected, normal.finish())
            assertEquals(debug.resume(), normal.snapshot())
            assertEquals(debug.stats(), normal.stats())
            assertEquals(0, debug.stats().heapUsed)
        }
    }

    @Test fun capturesSurviveCollectionAndNestedReturns() {
        verify("""
            fun main() {
                let a = [40];
                let f = lambda(x: Int) => lambda(y: Int) => a[0] + x + y;
                let g = f(1);
                for(let i=0;i<50;i++){let garbage=[i];}
                return g(1);
            }
        """, 42, 14)
        verify("""
            fun main() = map(twice,21);
            fun map<T,R>(f: Fn<T,R>, value:T): R = f(value);
            fun twice(x:Int) = x*2;
        """, 42)
    }

    @Test fun tabulateCreatesIndependentRowsAndCapturesIndices() {
        verify("""
            fun main(){
                let n=2;
                let grid:Array<Array<Long>> = tabulate(n, lambda(i:Int) =>
                    tabulate(3, lambda(j:Int) => Long(10*i+j)));
                grid[0][1]=31L;
                let mask=1L << 63;
                mask >>>= 63;
                assert((mask | 2L) == 3L && (~0L ^ -1L) == 0L);
                return Int(grid[1][1] + grid[0][1]);
            }
        """, 42)
    }

    @Test fun longDivisionFaultPreservesOperandsAndCounters() {
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile("fun main() = Int(42L / 0L);")
            val fast = vm.debug(program)
            val stepped = vm.debug(program)
            assertFailsWith<ArithmeticException> { fast.finish() }
            assertFailsWith<ArithmeticException> { stepped.resume() }
            assertEquals(fast.snapshot(), stepped.snapshot())
            assertEquals(fast.stats(), stepped.stats())
            assertEquals(6, fast.stats().heapUsed)
        }
    }

    @Test fun numericComparisonsRespectSignedZeroAndNaN() {
        verify("""
            fun main() {
                let n = -9223372036854775808L;
                assert(n < -1L);
                assert(n - 1L == 9223372036854775807L);
                let f = 0.0 / 0.0;
                assert(f != f && !(f >= f) && !(f < f));
                assert(-0.0 == 0.0);
                let x = 4.0e1;
                x += 2.0;
                return Int(Long(x));
            }
        """, 42)
    }

    @Test fun enumSelectionAndNestedGenericArrayElementsAreTyped() {
        verify("""
            enum State { On, Off }
            struct Pair<A,B> { a:A, b:B }
            fun main(){
                let grid:Array<Array<Int>>=[[1,2],[3,4]];
                grid[0][0]=40;
                let box=Pair(grid,State.On);
                switch(box.b) {
                    case State.On: return box.a[0][0] + box.a[0][1];
                    default: return 0;
                }
            }
        """, 42)
    }

    @Test fun inferenceFlowsFromArgumentsDefaultsAndForwardConstants() {
        verify("""
            const ready=valid;
            const valid=true;
            fun decorate(text, suffix="!") = text + suffix;
            fun call(f, value) = f(value);
            fun main() {
                let format = lambda(name:String) => decorate(name);
                assert(ready && call(format, "Ada") == "Ada!");
                return 42;
            }
        """, 42)
    }

    @Test fun typedFunctionsRejectInvalidFlowsBeforeExecution() {
        for (source in listOf(
            "const flag: Bool=1; fun main()=flag;",
            "fun id(x)=x;fun main(){id(1);return id(true);}",
            "fun main(){let x=1;x=false;return 0;}",
            "fun main(){if(1){return 2;}return 0;}",
            "fun main(){let x=[[1]];x[0][0]=true;return 0;}",
            "fun main()=true ? 1 : false;",
            "fun main()=1L+1;",
            "fun main()=1.5;",
            "fun main()=bad(1,true); fun bad<T>(a:T,b:T):T=a;",
            "fun main(){let f=lambda(x:Int)=>x;return f(false);}",
            "fun main(){let a=[true,1];return 0;}",
            "enum A{X} enum B{X} fun main()=A.X==B.X;",
            "fun main()=f(); fun f(){if(true){return 1;}return false;}"
        )) for (mode in listOf(false, true)) {
            assertFailsWith<IllegalArgumentException>(source) { VmCompiler(mode).compile(source) }
        }
    }

    @Test fun privateDeclarationsAreLocalEvenWithSharedImports() {
        val dir = createTempDirectory().toFile()
        try {
            File(dir, "lib.xyj").writeText("private fun hidden()=42; public fun answer()=hidden();")
            val main = File(dir, "main.xyj")
            for (alias in listOf("", " as lib")) {
                val prefix = if (alias.isEmpty()) "" else "lib."
                fun source(name: String) = main.writeText("import \"lib.xyj\"$alias; fun main()=$prefix$name();")
                source("answer")
                assertEquals(42, vm.run(VmCompiler().compile(main)))
                source("hidden")
                assertFailsWith<IllegalArgumentException> { VmCompiler().compile(main) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
