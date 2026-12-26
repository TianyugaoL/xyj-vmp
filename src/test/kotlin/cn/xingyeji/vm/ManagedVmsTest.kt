package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.assembly.VmAssembler
import cn.xingyeji.vmp.vm.assembly.VmDisassembler
import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine
import cn.xingyeji.vmp.vm.runtime.VmHeap
import kotlin.test.*

class ManagedVmsTest {
    @Test fun repeatedCollectionsKeepOnlyTheCurrentChildAcrossBusyAndSparseCycles() {
        val heap = VmHeap(256)
        val parent = heap.allocate(1)
        var previous = 0
        repeat(100) { round ->
            val child = heap.allocate(1)
            heap.set(child, 0, round)
            heap.set(parent, 0, child, reference = true)
            repeat(if (round % 10 == 9) 1 else 60) { heap.allocate(0) }
            heap.mark(parent)
            heap.sweep()
            assertEquals(4, heap.used)
            assertEquals(round, heap.get(heap.get(parent, 0), 0))
            if (previous != 0) assertFailsWith<IllegalArgumentException> { heap.array(previous) }
            previous = child
        }
    }

    @Test fun retainedChildMatchesSteppingDuringFrequentCollections() {
        val code = VmAssembler().assemble("""
            MANAGE
            PUSH 1
            ALLOC
            STORE 2
            LOAD 2
            PUSH 0
            PUSH 2
            ALLOC
            ASET
            loop: PUSH 0
            ALLOC
            DROP
            LOAD 0
            PUSH 1
            SUB
            STORE 0
            LOAD 0
            JZ end
            JMP loop
            end: LOAD 2
            PUSH 0
            AGET
            LEN
            RET
        """.trimIndent())
        // The 60th allocation triggers collection at step 601.
        for (limit in listOf(599, 600, 601, 602, 10_000)) {
            val machine = VmMachine(limit, 16)
            val fast = machine.debug(VmProgram.fromByteArray(code.toByteArray()), intArrayOf(800), VmEnvironment(64))
            val debug = machine.debug(code, intArrayOf(800), VmEnvironment(64))
            val expected = runCatching { debug.resume().result }
            val actual = runCatching { fast.finish() }
            assertEquals(expected.exceptionOrNull()?.message, actual.exceptionOrNull()?.message)
            assertEquals(debug.snapshot(), fast.snapshot())
            assertEquals(debug.stats(), fast.stats())
            if (limit == 10_000) assertEquals(2, actual.getOrThrow())
        }
    }

    @Test fun collectionTracesSharedCyclesAcrossTableGrowthAndShrinkage() {
        val heap = VmHeap(4096)
        val root = heap.allocate(128)
        val children = IntArray(64) { heap.allocate(1) }
        for ((i, child) in children.withIndex()) {
            heap.set(root, i, child, reference = true)
            heap.set(root, i + children.size, child, reference = true)
            heap.set(child, 0, root, reference = true)
        }
        repeat(3) {
            repeat(512) { heap.allocate(0) }
            heap.mark(root)
            heap.mark(root)
            heap.sweep()
            assertEquals(257, heap.used)
            for (child in children) assertEquals(root, heap.get(child, 0))
        }
        heap.sweep()
        assertEquals(0, heap.used)
        assertFailsWith<IllegalArgumentException> { heap.array(root) }
    }

    @Test fun sharedChildrenSurviveCollectionsInDecodedLoops() {
        compare("""
            fun main() {
                val row = [42]
                val shared = [row, row, row, row]
                var n = 400
                var sum = 0
                while (n > 0) {
                    val scratch = [n, n, n]
                    sum += shared[n % 4][0]
                    n--
                }
                return sum
            }
        """, 16_800, 16)
    }

    @Test fun reusedFrameTagsTrackOnlyTheCurrentArgumentsDuringCollection() {
        compare("""
            fun read(a: Array<Int>) {
                val scratch = [0]
                return a[0]
            }
            fun churn(n: Int) {
                val fresh = [n, n, n]
                return fresh[0]
            }
            fun main() {
                var total = 0
                for (i in 0 until 100) {
                    total += read([i])
                    total += churn(1)
                }
                return total
            }
        """, 5050, 4)
    }

    private val vm = VmMachine(100_000, 512, 64)

    private fun compare(source: String, expected: Int, heap: Int = 16) {
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile(source)
            val binary = VmProgram.fromByteArray(program.toByteArray())
            val assembly = VmAssembler().assemble(VmDisassembler().disassemble(program))
            assertEquals(binary.words, assembly.words)
            val fast = vm.debug(binary, environment = VmEnvironment(heap))
            val debug = vm.debug(assembly, environment = VmEnvironment(heap))
            assertEquals(expected, fast.finish())
            assertEquals(debug.resume(), fast.snapshot())
            assertEquals(debug.stats(), fast.stats())
            assertEquals(0, fast.stats().heapUsed)
        }
    }

    @Test fun managedValuesSurviveStoresAndReturnsWithEitherOptimizer() {
        compare("""
            import "std:text" as text;
            struct Value { label: String }
            global saved: Value;
            fun echo(s)=s;
            fun main(){
                saved=Value(text.trim(" 🌍 "));
                assertEq("🌍", echo(saved.label));
                assert(echo("abc") == "abc");
                assertNe("abc", echo("def"));
                for(let i=0;i<30;i++){let x=[i];}
                return saved.label[0];
            }
        """, 0x1f30d, 16)
    }

    @Test fun adaptiveCollectionPreservesLiveDataAndBoundsGarbage() {
        val program = VmCompiler().compile("""
            fun main(){
                let a=alloc(70000);
                a[0]=42;
                for(let i=0;i<20;i++){let b=alloc(20000);b[0]=i;}
                return a[0];
            }
        """)
        fun session() = vm.debug(program, environment = VmEnvironment(300_000).apply { adaptiveHeap = true })
        val fast = session()
        val debug = session()
        assertEquals(42, fast.finish())
        assertEquals(debug.resume(), fast.snapshot())
        assertEquals(debug.stats(), fast.stats())
        assertTrue(fast.stats().heapPeak in 90_002..200_000)
    }

    @Test fun adaptiveHeapFailurePreservesTheSameDebuggerState() {
        val program = VmCompiler().compile("""
            fun main(){
                let a=alloc(70000);
                a[0]=42;
                let b=alloc(40000);
                return a[0]+len(b);
            }
        """)
        fun session() = vm.debug(program, environment = VmEnvironment(100_000).apply { adaptiveHeap = true })
        val fast = session()
        val debug = session()
        val failure = assertFails { fast.finish() }
        assertContains(failure.message.orEmpty(), "Heap limit")
        assertEquals(failure.message, assertFails { debug.resume() }.message)
        assertEquals(debug.snapshot(), fast.snapshot())
        assertEquals(debug.stats(), fast.stats())
        assertEquals(70_001, fast.stats().heapUsed)
    }

    @Test fun exhaustedHandlesNeverWrapOrReuseFreedNumbers() {
        val heap = VmHeap(4, Int.MAX_VALUE)
        val last = heap.allocate(0)
        assertEquals(Int.MAX_VALUE, last)
        heap.free(last)
        assertContains(assertFails { heap.allocate(0) }.message.orEmpty(), "exhausted")
        assertEquals(0, heap.used)
    }

    @Test fun removedCollectionEntriesDoNotKeepReferencesAlive() {
        compare("""
            import "std:deque";
            fun main(){
                let q=dequeNew(1);
                dequePushBack(q,[1]);dequePopFront(q);
                dequePushFront(q,[2]);dequePopBack(q);
                dequePushBack(q,[3]);dequeClear(q);
                return [42][0];
            }
        """, 42, 8)
        compare("""
            import "std:map";
            fun main(){
                let m=mapNew();
                mapPut(m,1,[1]);mapRemove(m,1);
                mapPut(m,2,[2]);mapClear(m);
                return [42][0];
            }
        """, 42, 20)
    }

    @Test fun wideFramesWorkAtRootInRecursiveCallsAndInTestSessions() {
        val names = (1..40).joinToString(",") { "x$it" }
        val values = (1..40).joinToString(",") { it.toString() }
        val locals = (1..40).joinToString("") { "let v$it=$it;" }
        compare("""
            fun main(){ $locals { let a=1; } { let b=2; } return v40 + sum(3,$values); }
            fun sum(n,$names): Int { $locals if(n == 0){return v40;}return x40+sum(n-1,$names); }
        """, 200)
        for (mode in listOf(false, true)) {
            val suite = VmCompiler(mode).compileTests("fun test_wide(){ $locals assertEq(40,v40);return; }")
            val hits = BooleanArray(suite.code.sourceLines.size)
            val session = suite.session("test_wide", vm, VmEnvironment())
            assertEquals(0, session.finishWithCoverage(hits))
            assertEquals(40, session.snapshot().locals.size)
            assertTrue(hits.any { it })
        }
        assertFailsWith<IllegalArgumentException> { VmAssembler().assemble("FRAME 257") }
    }

    @Test fun cyclesAliasesAndStackTemporariesSurviveOnlyWhileReachable() {
        compare("""
            global saved;
            fun make(n) { let a=[n];return a; }
            fun churn() {
                for(let i=0;i<60;i++){
                    val cycle: Array = [0];
                    cycle[0]=cycle;
                    if(i%2 != 0){continue;}
                }
                return 1;
            }
            fun sum(a,b)=a[0]+b;
            fun main() {
                let one=1;
                { let child=make(20); saved=[child]; }
                let alias=saved;
                saved=0;
                return sum(make(21), churn()) + alias[0][0];
            }
        """, 42, 8)
        compare("fun main(){let n=1;{let a=[9];}let x=[42];return x[0];}", 42, 2)
    }

    @Test fun failedAllocationKeepsLiveReferencesAndFaultState() {
        for (mode in listOf(false, true)) {
            val program = VmCompiler(mode).compile("fun main(){let x=[7];let y=[8];return x[0]+y[0];}")
            val fast = vm.debug(program, environment = VmEnvironment(2))
            val debug = vm.debug(program, environment = VmEnvironment(2))
            assertFailsWith<IllegalStateException> { fast.finish() }
            assertFailsWith<IllegalStateException> { debug.resume() }
            assertEquals(fast.snapshot(), debug.snapshot())
            assertEquals(fast.stats(), debug.stats())
            assertContentEquals(intArrayOf(7), fast.inspectArray(1))
        }
    }

    @Test fun structsStringsAndRuntimeDefaultsAreManagedAcrossCalls() {
        compare("""
            global calls;
            struct Item { name: String, count: Int }
            struct Box { item: Item }
            fun next(const x: Int): Int { calls++; return x+1; }
            fun make(n: Int, k: Int=next(n), v: Int=next(k), title: String="🌍"): Item =
                Item(title+"!", v);
            fun main() {
                let b: Box=Box(make(36));
                let copy=b;
                copy.item.count+=1;
                copy.item.name+="中";
                assert(b.item.name=="🌍!中");
                assert(b.item.name!="🌍!");
                for(let i=0;i<100;i++){ let other=make(1,2,3,"A"); }
                return b.item.count+calls+1;
            }
        """, 42, 28)
        compare("""
            fun make(x, a=[x], b=a[0]+1)=b;
            fun main()=make(19) + make(21, [21]);
        """, 42, 4)
    }

    @Test fun aliasedModulesKeepTypesFunctionsAndGlobalsSeparate() {
        val dir = kotlin.io.path.createTempDirectory("namespaces").toFile()
        try {
            for ((file, value) in listOf("one" to 10, "two" to 20)) {
                dir.resolve("$file.xyj").writeText("""
                    const N=$value;
                    global calls;
                    struct Box { value: Int }
                    fun make(): Box { calls++; return Box(N); }
                    fun run(): Int = make().value + calls;
                """)
            }
            val main = dir.resolve("main.xyj")
            main.writeText("""
                import "one.xyj" as a;
                import "two.xyj" as b;
                import "one.xyj" as same;
                fun main() {
                    let box: a.Box=a.make();
                    return box.value + same.calls + b.run() + a.N;
                }
            """)
            for (mode in listOf(false, true)) assertEquals(42, vm.run(VmCompiler(mode).compile(main)))
            main.writeText("""import "one.xyj" as a; fun main()=a.missing();""")
            assertContains(assertFails { VmCompiler().compile(main) }.message.orEmpty(), "Unknown member")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun knownTypeErrorsAreRejectedBeforeExecution() {
        for (source in listOf(
            "fun main(): Int = true;",
            "fun main(){let n:Int=1;n=false;return n;}",
            "fun f(n: Bool)=0; fun main()=f(1);",
            "struct P{x:Int} fun main()=P(true).x;",
            "struct P{x:Int} fun main()=P(1).y;",
            "struct P{x:Int} fun main(){let p=P(1);p.x=false;return 0;}",
            "fun main(){let s:Missing=0;return s;}",
            "fun f(n:Bool=1)=0; fun main()=f();",
            "fun main()=readln()+3;"
        )) for (mode in listOf(false, true)) {
            val error = assertFailsWith<IllegalArgumentException>(source) { VmCompiler(mode).compile(source) }
            assertContains(error.message.orEmpty(), "column")
        }
    }
}
