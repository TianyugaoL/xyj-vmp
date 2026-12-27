package cn.xingyeji.vmp

import cn.xingyeji.vmp.cli.VmCli
import cn.xingyeji.vmp.vm.model.VmBuilder
import cn.xingyeji.vmp.vm.runtime.VmMachine
import java.io.IOException
import java.nio.file.Files
import kotlin.system.exitProcess

private fun runEditor(args: Array<String>): Int {
    val windows = System.getProperty("os.name").startsWith("Windows")
    val script = checkNotNull(VmCli::class.java.getResourceAsStream("/vmp/editor.py")).use { it.readBytes() }
    val java = java.io.File(System.getProperty("java.home"), "bin/java").path
    val toolArgs = listOf(java, "-cp", System.getProperty("java.class.path"), "cn.xingyeji.vmp.MainKt") + args
    val temp = if (windows) Files.createTempFile("vmp-editor-", ".py") else null
    try {
        if (temp != null) Files.write(temp, script)
        val scriptArgs = if (temp != null) listOf(temp.toString()) else listOf("-c", script.toString(Charsets.UTF_8))
        val command = listOf("-I", "-X", "utf8") + scriptArgs + toolArgs
        fun launch(python: String) = ProcessBuilder(listOf(python) + command).inheritIO().start().waitFor()
        // On Windows the Store's python3 shim can exit 9009 even when python.exe is installed.
        if (windows) {
            val result = try { launch("python") } catch (_: IOException) { 9009 }
            if (result != 9009) return result
        }
        return launch("python3")
    } finally {
        temp?.let(Files::deleteIfExists)
    }
}

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        val program = VmBuilder().push(1).push(2).add().push(3).mul().build()
        println(VmMachine().run(program))
        return
    }
    val status = if (args.first() == "lsp" || args.first() == "fmt") {
        try {
            runEditor(args)
        } catch (e: Exception) {
            System.err.println("vmp: ${e.message}")
            1
        }
    } else {
        val reader = System.`in`.bufferedReader(Charsets.UTF_8)
        val writer = System.out.bufferedWriter(Charsets.UTF_8)
        VmCli(reader::readLine) { line ->
            writer.write(line)
            writer.write("\n")
            writer.flush()
        }.executeForProcess(args.toList())
    }
    if (status != 0) exitProcess(status)
}
