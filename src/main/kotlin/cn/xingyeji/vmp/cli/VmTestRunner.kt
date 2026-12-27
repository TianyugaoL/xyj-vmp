package cn.xingyeji.vmp.cli

import cn.xingyeji.vmp.report.*
import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.compiler.VmsSuite
import cn.xingyeji.vmp.vm.runtime.VmMachine
import cn.xingyeji.vmp.vm.source.isXyjPath
import cn.xingyeji.vmp.vm.source.tokenize
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal class VmTestRunner(
    private val input: () -> String?,
    private val output: (String) -> Unit,
    private val diagnostics: (String) -> Unit
) {
    fun run(options: VmOptions) {
        val paths = options.positional
        require(paths.isNotEmpty() && paths.count { it == "-" } <= 1) { "Expected .xyj files, directories or a single -" }
        val list = "--list" in options
        val failFast = "--fail-fast" in options
        val filter = options["--filter"].orEmpty()
        val exact = options["--exact"]
        val exclude = options["--exclude"]
        val minimum = options["--min-coverage"]?.toInt() ?: 0
        val compiler = VmCompiler(optimize = options.level?.let { it == "-O1" } ?: ("--coverage" !in options))
        val machine = options.machine()
        var matched = 0
        var passed = 0
        var failed = 0
        var errors = 0
        var belowMinimum = 0
        val seen = mutableSetOf<File>()
        val files = sequence {
            for (path in paths) {
                val entries = testFiles(path, failFast) { message ->
                    errors++
                    diagnostics("ERROR $message")
                }
                if (failFast && errors > 0) break
                yieldAll(entries)
            }
        }
        for (path in files) {
            val suite = try {
                if (path == "-") compiler.compileTests(generateSequence(input).joinToString("\n"))
                else {
                    val file = File(path)
                    require(isXyjPath(file.name)) { "Expected a .xyj test file" }
                    if (!seen.add(file.canonicalFile)) continue
                    compiler.compileTests(file)
                }
            } catch (e: Exception) {
                if (e !is IllegalArgumentException && e !is IOException) throw e
                errors++
                diagnostics("ERROR $path: ${e.message}")
                if (failFast) break
                continue
            }
            val selected = suite.names.filter { name ->
                (exact == null || name == exact) && filter in name && (exclude == null || exclude !in name)
            }
            if (selected.isEmpty()) continue
            val coverage = if (!list && "--coverage" in options) {
                VmCoverage(suite.code, path, suite.names, "--coverage-detail" in options)
            } else null
            for (name in selected) {
                matched++
                val id = "$path::$name"
                if (list) {
                    output(id)
                    continue
                }
                try {
                    runTest(options, machine, suite, path, name, coverage)
                    output("PASS $id")
                    passed++
                } catch (e: Exception) {
                    if (e !is IOException && e !is IllegalStateException) throw e
                    failed++
                    diagnostics("FAIL $id: ${e.message}")
                    if (failFast) break
                }
            }
            if (coverage != null) belowMinimum += coverage.report(diagnostics, minimum)
            if (failFast && (failed > 0 || belowMinimum > 0)) break
        }
        if (!list) output("Tests: passed=$passed failed=$failed errors=$errors")
        require(failed + errors == 0) { "$failed test failures, $errors file errors" }
        require(matched > 0) {
            "No tests matched '${exact ?: filter}'" + (exclude?.let { " excluding '$it'" } ?: "")
        }
        require(belowMinimum == 0) { "Coverage below $minimum% in $belowMinimum file(s)" }
    }

    private fun testFiles(path: String, failFast: Boolean, reportError: (String) -> Unit): List<String> {
        val root = File(path)
        if (path == "-" || !root.isDirectory) return listOf(path)
        var scanFailed = false
        var foundSource = false
        val files = mutableListOf<String>()
        val entries = root.walkTopDown()
            .onEnter { it == root || !Files.isSymbolicLink(it.toPath()) }
            .onFail { file, error ->
                scanFailed = true
                reportError(error.message ?: "Cannot scan $file")
            }
        for (entry in entries) {
            if (scanFailed && failFast) break
            if (isXyjPath(entry.name) && entry.isFile && !Files.isSymbolicLink(entry.toPath())) {
                foundSource = true
                // A helper may use imports rooted at its caller. Only compile test entries here.
                try {
                    val tokens = tokenize(entry.readText())
                    if ((0 until tokens.lastIndex).any {
                            tokens[it].text == "fun" && tokens[it + 1].text.startsWith("test_")
                        }) files.add(entry.path)
                } catch (e: Exception) {
                    if (e !is IOException && e !is IllegalArgumentException) throw e
                    // Keep the usual sorted file diagnostics and fail-fast behavior.
                    files.add(entry.path)
                }
            }
        }
        if (!scanFailed && !foundSource) reportError("$path: No .xyj files found")
        files.sort()
        return files
    }

    private fun runTest(
        options: VmOptions, machine: VmMachine, suite: VmsSuite, path: String, name: String, coverage: VmCoverage?
    ) {
        val id = "$path::$name"
        // Reopen the input for each test, keeping memory bounded even for large fixtures.
        options["--input"]?.let { File(it).bufferedReader(Charsets.UTF_8) }.use { data ->
            val env = options.environment(emptyList(), { data?.readLine() }) {
                if ("--verbose" in options) output("OUT $id $it")
            }
            val session = suite.session(name, machine, env)
            if ("--check-heap" in options) session.trackAllocations()
            try {
                val result = coverage?.finish(session) ?: session.finish()
                check(result == 0) { "Test returned $result, expected 0" }
                if ("--check-heap" in options) session.checkHeap(suite.code)
            } catch (e: Exception) {
                throw IllegalStateException(suite.code.failure(session, path, e, trace = true, limitSource = options::limitSource), e)
            } finally {
                if ("--stats" in options) diagnostics("$id ${session.statsReport()}")
            }
        }
    }
}
