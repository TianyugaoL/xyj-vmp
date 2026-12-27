package cn.xingyeji.vm

import cn.xingyeji.vmp.vm.source.VmsPackages
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class PackageGraphTest {
    @Test fun graphSharesCompilerResolutionAndDiffNeverRewritesTheLock() {
        val root = createTempDirectory("graph").toRealPath()
        try {
            val entry = root.resolve("main.xyj").toFile()
            val helper = root.resolve("helper.xyj").toFile()
            val pkg = root.resolve("data.xyj").toFile()
            entry.writeText("import helper\nfun main() = helper.answer()")
            helper.writeText("import \"pkg:answer\" as a\nfun answer() = a.value()")
            pkg.writeText("fun value() = 42")
            val output = mutableListOf<String>()
            fun run(vararg args: String) {
                output.clear()
                VmsPackages(root).command(args.toList()) { output.add(it) }
            }
            run("add", "answer", "data.xyj")
            val lock = root.resolve("xyj.lock").toFile()
            val original = lock.readBytes()
            run("graph", "main.xyj")
            assertContains(output, "main.xyj -> helper.xyj [local]")
            assertContains(output, "helper.xyj -> data.xyj [pkg:answer]")
            run("diff")
            assertTrue(output.isEmpty())
            helper.writeText("import main\nfun answer() = 7")
            assertContains(assertFails { run("graph", "main.xyj") }.message.orEmpty(), "Circular import")
            pkg.writeText("fun value() = 0")
            assertFails { run("diff") }
            assertContains(output.single(), "actual=")
            assertTrue(pkg.delete())
            assertFails { run("diff") }
            assertContains(output.single(), "actual=missing")
            assertContentEquals(original, lock.readBytes())
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
