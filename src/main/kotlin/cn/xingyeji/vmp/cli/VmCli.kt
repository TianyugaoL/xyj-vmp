package cn.xingyeji.vmp.cli

import cn.xingyeji.vmp.debug.VmDebugger
import cn.xingyeji.vmp.protect.ArtifactFormat
import cn.xingyeji.vmp.report.*
import cn.xingyeji.vmp.vm.assembly.VmAssembler
import cn.xingyeji.vmp.vm.assembly.VmDisassembler
import cn.xingyeji.vmp.vm.compiler.VmCompiler
import cn.xingyeji.vmp.vm.source.bufferSymbols
import cn.xingyeji.vmp.vm.source.isXyjPath
import cn.xingyeji.vmp.vm.source.VmsLibrary
import cn.xingyeji.vmp.vm.source.VmsPackages
import cn.xingyeji.vmp.vm.model.VmArchive
import cn.xingyeji.vmp.vm.model.VmCode
import cn.xingyeji.vmp.vm.model.VmAssembly
import cn.xingyeji.vmp.vm.model.VmProgram
import cn.xingyeji.vmp.vm.model.VmSourceMap
import cn.xingyeji.vmp.vm.runtime.VmSession
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW

internal class VmCli(
    private val input: () -> String?,
    private val output: (String) -> Unit,
    private val diagnostics: (String) -> Unit
) {
    constructor(input: () -> String?, output: (String) -> Unit) :
        this(input, output, { System.err.println(it) })

    private val usage = """
        vmp pkg init | add NAME PATH.xyj | remove NAME | list | check | diff | graph ENTRY.xyj
        vmp fmt [--check|--write] <file.xyj|->   Format XYJ (stdout by default)
        vmp lsp                             Language server over stdio (Python 3)
        vmp --version | -V               Show the build version
        vmp stdlib [MODULE]                List bundled modules or show their functions
        vmp stdlib --methods [String|Array] [--find NAME] [--jsonl]   List callable methods
        vmp stdlib --defaults             List functions available without imports
        vmp stdlib --find NAME             Search function names across bundled modules
        vmp assemble <source.vmasm|-> <output.vmp>
        vmp compile [-O0|-O1] [--source-map] <source.xyj|-> <output.vmp|app.xyjar>  Default -O1
        vmp check [--jsonl] [-O0|-O1|--both] [--max-instructions=N] <file|-> ...   Validate without running (- reads XYJ)
        vmp verify [-O0|-O1] [--args N] [--locals] [--assigned] [--refs] <file|->   Verify stack heights (- reads assembly)
        --locals       Also check local slot bounds assuming no integer arguments
        --assigned     Include --locals and require arguments or stores before local reads
        --refs         Include --locals and reject definite scalars used as heap references
        vmp opcodes [prefix|0xNN]       List logical opcodes and operand kinds
        vmp inspect [--storage] <file.vmp|app.xyjar>   Show encoded sizes and opcode counts without running
        vmp protect <input> <output> 'pkg.Class#method(II)I' ...   Virtualize static methods and lambda bodies in a JAR or DEX
        vmp protect list <input> [pkg.Class]   Show compatible methods and reasons for skipping others
        vmp protect --help                Show all DEX/JAR protection commands
        vmp disassemble [-O0|-O1] [--xyj] [--bytes] <file|->
        --bytes        Show file offsets, encoded bytes, logical PCs and branch labels
        vmp test [options] <file.xyj|dir|-> ...   Run test_* functions (directories searched recursively)
        vmp run [options] <file|-> [integers...] [-- text arguments...]
        vmp debug [options] <file> [integers...] [-- text arguments...]
        VM files: .xyj, .vmasm, .vmp or .xyjar. Check also accepts .dex and .jar.
        Use - for assembly text from stdin (XYJ source for compile/check).
        Default: unlimited steps, on-demand stack and frames, JVM-sized heap.
        --sandbox      Apply VM resource limits only (no process isolation).
        Optional overrides before file (sandbox defaults in parentheses):
        --max-steps N (${VmOptions.SANDBOX_STEPS}), --stack-size N (${VmOptions.SANDBOX_STACK}),
        --max-depth N (${VmOptions.SANDBOX_DEPTH}), --heap-size N (${VmOptions.SANDBOX_HEAP})
        --input FILE   Read program data from a UTF-8 file instead of stdin
        --output FILE  Write program output to a new UTF-8 file (result and debugger stay on stdout)
        --quiet        Hide the final return value (run only)
        --jsonl        Emit one check result per input on stdout, including failures
        --max-instructions=N  Fail check above N instructions per file (O1 for --both)
        --both         Compare -O0 and -O1 instruction counts for XYJ sources (check only)
        --args N       Verify with N integer entry arguments, enabling local checks (verify only)
        --verify       Require stack verification before opening program I/O (run only)
        --verify-locals  Verify stack and local slot bounds using the supplied integers (run only)
        --verify-assigned  Also reject local reads relying on implicit zero initialization (run only)
        --verify-refs  Check stack, local bounds and definite scalar misuse before I/O (run only)
        --source-map   Write (compile) or read (run/debug) a .vmp.map sidecar for file input
        --stats        Write execution counters to stderr
        --stats-detail Include allocation and collection counters in --stats
        --timeout-ms N Limit active execution time per session (positive milliseconds)
        --trace        Include a call stack on failure (run/debug)
        --diagnostics=jsonl  Emit structured JSONL error diagnostics to stderr
        --coverage-detail  Add function and conditional edge counts to line coverage
        --coverage     Report source lines hit and missed (run/test, defaults to -O0 for XYJ)
        --check-heap   Fail if arrays remain after return (run/test)
        test options:  --list, --filter TEXT or --exact NAME, --exclude TEXT, --fail-fast, --verbose
        --min-coverage N  Require at least N percent of lines in each file (test, implies --coverage)
        debug --test NAME <file.xyj>  Start at the named test instead of main
        --xyj          Read XYJ source from stdin with run - or disassemble -
        -- TEXT...     After the file and integers, pass strings to argc() and arg(i)
        -O0 / -O1      Disable / enable XYJ optimizations (debug defaults to -O0, others to -O1)
    """.trimIndent()

    private class Invocation(args: List<String>) {
        val arguments = when {
            args.firstOrNull() == "--diagnostics=jsonl" -> args.drop(1)
            args.take(2) == listOf("--diagnostics", "jsonl") -> args.drop(2)
            else -> args
        }
        val command = arguments.firstOrNull()
        private val flags = arguments.takeWhile { it != "--" }
        val jsonl = arguments.size != args.size || "--diagnostics=jsonl" in flags ||
            flags.windowed(2).any { it[0] == "--diagnostics" && it[1] == "jsonl" }
    }

    fun executeForProcess(args: List<String>): Int {
        val invocation = Invocation(args)
        return try {
            execute(invocation)
            0
        } catch (e: Exception) {
            diagnostics(if (invocation.jsonl) VmDiagnostics.formatError(e, invocation.command) else "vmp: ${e.message}")
            1
        }
    }

    fun execute(args: List<String>) = execute(Invocation(args))

    private fun execute(invocation: Invocation) {
        val cleanedArgs = invocation.arguments
        val level = cleanedArgs.getOrNull(1)?.takeIf { it == "-O0" || it == "-O1" }
        val first = if (level == null) 1 else 2
        val command = invocation.command ?: throw IllegalArgumentException(usage)
        val diag: (String) -> Unit = if (invocation.jsonl) {
            { message -> diagnostics(VmDiagnostics.formatError(IllegalArgumentException(message), command)) }
        } else diagnostics
        when (command) {
            "help", "--help", "-h" -> return output(usage)
            "--version", "-V" -> {
                require(cleanedArgs.size == 1) { usage }
                val version = checkNotNull(javaClass.getResourceAsStream("/vmp/version.txt"))
                    .bufferedReader().use { it.readText().trim() }
                output("vmp $version")
            }
            "pkg" -> VmsPackages(File(".").toPath().toRealPath()).command(cleanedArgs.drop(1), output)
            "check-buffer" -> {
                require(cleanedArgs.size == 2 || cleanedArgs.size in 3..4 && cleanedArgs[2] in setOf("--imports", "--symbols")) { usage }
                val file = File(cleanedArgs[1]).absoluteFile
                val root = cleanedArgs.getOrNull(3)?.let(::File) ?: file.parentFile
                val source = generateSequence(input).joinToString("\n")
                if (cleanedArgs.size == 2) VmCompiler(false).checkBuffer(file, source)
                else VmCompiler(false).checkBuffer(file, source, root, onTokens = { tokens ->
                    if (cleanedArgs[2] == "--symbols") {
                        bufferSymbols(tokens) { kind, start, name ->
                            output(listOf("@", kind, start.line, start.column, name.line, name.column, name.text).joinToString("\t"))
                        }
                    }
                }) { visible, declaration ->
                    val path = root.resolve(checkNotNull(declaration.file)).toPath().toUri().toASCIIString()
                    output(listOf(visible, path, declaration.line, declaration.column, declaration.text).joinToString("\t"))
                }
            }
            "stdlib" -> {
                if (cleanedArgs.getOrNull(1) == "--methods") {
                    listMethods(cleanedArgs.drop(2))
                    return
                }
                if (cleanedArgs.getOrNull(1) == "--defaults") {
                    require(cleanedArgs.size == 2) { usage }
                    (VmsLibrary.providers.keys + VmsLibrary.defaultBuiltins).sorted().forEach(output)
                    return
                }
                if (cleanedArgs.getOrNull(1) == "--find") {
                    require(cleanedArgs.size == 3 && cleanedArgs[2].isNotBlank()) { usage }
                    var found = false
                    for (module in VmsLibrary.modules) {
                        for (signature in VmsLibrary.signatures(module)) {
                            val function = signature.removePrefix("fun ").substringBefore('(')
                            if (function.contains(cleanedArgs[2], ignoreCase = true)) {
                                output("$module $signature")
                                found = true
                            }
                        }
                    }
                    require(found) { "No library function matching '${cleanedArgs[2]}'" }
                    return
                }
                require(cleanedArgs.size <= 2) { usage }
                val name = cleanedArgs.getOrNull(1)
                if (name == null) VmsLibrary.modules.forEach { output("import \"$it\";") }
                else VmsLibrary.signatures("std:" + name.removePrefix("std:")).forEach(output)
            }
            "assemble", "compile" -> {
                val extension = if (command == "compile") "xyj" else "vmasm"
                val flags = if (command == "compile") " [-O0|-O1]" else ""
                val outputs = if (command == "compile") "<output.vmp> or <app.xyjar>" else "<output.vmp>"
                val syntax = "vmp $command$flags <source.$extension|-> $outputs"
                require(command == "compile" || level == null) { "Optimization levels apply only to .xyj source" }
                val mapped = command == "compile" && cleanedArgs.getOrNull(first) == "--source-map"
                val start = if (mapped) first + 1 else first
                require(cleanedArgs.size == start + 2) { "Expected an input and an output file. Usage: $syntax" }
                val source = cleanedArgs[start]
                val validSource = if (command == "compile") isXyjPath(source) else File(source).extension.equals(extension, true)
                require(source == "-" || validSource) {
                    val hint = if (command == "compile" && File(source).extension.equals("vmasm", true)) {
                        " Use 'vmp assemble' for .vmasm files."
                    } else ""
                    "Expected a .$extension input or -, got '$source'.$hint"
                }
                val target = File(cleanedArgs[start + 1])
                val archive = command == "compile" && target.extension.equals("xyjar", true)
                require(archive || target.extension.equals("vmp", true)) {
                    val formats = if (command == "compile") ".xyjar or .vmp" else ".vmp"
                    "Expected a $formats output file, got '$target'"
                }
                val targetPath = target.toPath().toAbsolutePath()
                require(!Files.exists(targetPath)) { "Output already exists: $target" }
                require(!mapped || (!archive && source != "-")) { "--source-map requires .xyj and .vmp files" }
                val sidecar = targetPath.resolveSibling("${target.name}.map")
                if (mapped) require(!Files.exists(sidecar)) { "Output already exists: $sidecar" }
                val compiled = if (mapped) VmCompiler(level != "-O0").compileMapped(File(source))
                    else load(source, extension, level)
                val bytes = if (archive) {
                    VmArchive.encode(compiled, if (source == "-") "main.xyj" else File(source).name, level ?: "-O1")
                } else compiled.program.toByteArray()
                val temp = Files.createTempFile(targetPath.parent, ".vmp-", ".tmp")
                try {
                    Files.write(temp, bytes)
                    if (mapped) {
                        val map = VmSourceMap.encode(compiled, bytes, File(source).name, level ?: "-O1")
                        val symbols = Files.createTempFile(targetPath.parent, ".map-", ".tmp")
                        try {
                            Files.write(symbols, map)
                            Files.move(symbols, sidecar)
                        } finally {
                            Files.deleteIfExists(symbols)
                        }
                    }
                    try {
                        Files.move(temp, targetPath)
                    } catch (error: java.io.IOException) {
                        if (mapped) Files.deleteIfExists(sidecar)
                        throw error
                    }
                } finally {
                    Files.deleteIfExists(temp)
                }
                output("Created $target")
            }
            "check" -> {
                var report = false
                var mode: String? = null
                var limit: Int? = null
                var index = 1
                while (index < cleanedArgs.size) {
                    val option = cleanedArgs[index]
                    when {
                        option == "--jsonl" -> {
                            require(!report) { "Duplicate --jsonl" }
                            report = true
                        }
                        option in setOf("-O0", "-O1", "--both") -> {
                            require(mode == null) { "Choose one of -O0, -O1 or --both" }
                            mode = option
                        }
                        option.startsWith("--max-instructions") -> {
                            require(limit == null) { "Duplicate --max-instructions" }
                            limit = option.substringAfter("=", "").toIntOrNull()
                            require(option.startsWith("--max-instructions=") && limit != null && limit >= 0) {
                                "Expected --max-instructions=N with a non-negative integer"
                            }
                        }
                        else -> break
                    }
                    index++
                }
                val paths = cleanedArgs.drop(index)
                require(paths.none { it in setOf("--jsonl", "--both", "-O0", "-O1") || it.startsWith("--max-instructions") }) {
                    "Usage: vmp check [--jsonl] [-O0|-O1|--both] [--max-instructions=N] <file|-> ..."
                }
                checkFiles(paths, mode?.takeUnless { it == "--both" },
                    both = mode == "--both", limit = limit, report = report, diag = diag
                )
            }
            "verify" -> {
                val args = cleanedArgs.drop(1).toMutableList()
                val path = args.removeLastOrNull()
                val at = args.indexOfFirst { it == "--args" || it.startsWith("--args=") }
                val count = if (at < 0) null else {
                    val option = args.removeAt(at)
                    val value = if (option == "--args") {
                        if (at < args.size) args.removeAt(at) else ""
                    } else option.substringAfter('=')
                    requireNotNull(value.toIntOrNull()?.takeIf { it >= 0 }) {
                        "--args requires a nonnegative integer"
                    }
                }
                val locals = args.remove("--locals")
                val assigned = args.remove("--assigned")
                val refs = args.remove("--refs")
                val optimization = args.singleOrNull()
                require(path != null && (path == "-" || !path.startsWith("-")) &&
                    (args.isEmpty() || optimization == "-O0" || optimization == "-O1")) {
                    "Usage: vmp verify [-O0|-O1] [--args N] [--locals] [--assigned] [--refs] <file|->"
                }
                output(load(path, level = optimization).verifyStackReport(path, count ?: if (locals || assigned || refs) 0 else null, assigned, refs))
            }
            "opcodes" -> {
                val query = cleanedArgs.getOrNull(1).orEmpty().uppercase()
                require(cleanedArgs.size == 1 || cleanedArgs.size == 2 && query.isNotBlank()) {
                    "Usage: vmp opcodes [prefix|0xNN]"
                }
                val matches = if (query.startsWith("0X")) {
                    val code = query.takeIf { it.matches(Regex("0X[0-9A-F]{2}")) }?.drop(2)?.toInt(16)
                    VmCode.entries.filter { it.code == code }
                } else VmCode.entries.filter { it.name.startsWith(query) }
                require(matches.isNotEmpty()) { "Unknown opcode or prefix '$query'" }
                for (op in matches.sortedBy { it.code }) {
                    output("0x%02X %s operand=%s".format(op.code, op.name, op.operandKind.name.lowercase()))
                }
            }
            "inspect" -> {
                val storage = cleanedArgs.getOrNull(1) == "--storage"
                val file = File(cleanedArgs.last())
                require(cleanedArgs.size == (if (storage) 3 else 2) && file.extension.lowercase() in setOf("vmp", "xyjar")) {
                    "Usage: vmp inspect [--storage] <file.vmp> or <app.xyjar>"
                }
                if (file.extension.equals("xyjar", true)) {
                    val (image, info) = VmArchive.inspect(file)
                    output("XYJ v1 entry=main optimization=${image.level} functions=${image.assembly.program.functions.size}")
                    image.modules.forEach { output("module $it") }
                    info.report(output, storage)
                } else VmProgram.inspect(VmProgram.readFile(file)).report(output, storage)
            }
            "protect" -> {
                if (cleanedArgs.getOrNull(1) == "check") checkFiles(cleanedArgs.drop(2), artifactsOnly = true, diag = diag)
                else VmProtection(input, output).run(cleanedArgs.drop(1))
            }
            "disassemble" -> disassemble(cleanedArgs)
            "test" -> VmTestRunner(input, output, diag).run(VmOptions(command, cleanedArgs.drop(1)))
            "run", "debug" -> run(VmOptions(command, cleanedArgs.drop(1)), command == "debug", diag)
            else -> throw IllegalArgumentException(usage)
        }
    }

    private fun disassemble(args: List<String>) {
        val syntax = "Usage: vmp disassemble [-O0|-O1] [--xyj] [--bytes] <file|->"
        require(args.size >= 2) { syntax }
        val options = args.subList(1, args.lastIndex)
        val path = args.last()
        val vms = "--xyj" in options
        val bytes = "--bytes" in options
        val levels = options.filterNot { it == "--xyj" || it == "--bytes" }
        require(options.distinct().size == options.size && !path.startsWith("--")) { syntax }
        require(levels.isEmpty() || levels.singleOrNull() in setOf("-O0", "-O1")) { syntax }
        require(!vms || path == "-") { "--xyj requires - as input" }
        val file = File(path)
        val printer = VmDisassembler()
        if (bytes && file.extension.equals("vmp", true)) {
            require(levels.isEmpty()) { "Optimization levels apply only to .xyj source" }
            output(printer.disassembleBytes(VmProgram.readFile(file)))
            return
        }
        val assembly = load(path, if (vms) "xyj" else "vmasm", levels.singleOrNull())
        if (bytes) {
            val functions = assembly.program.functions
            val labels = assembly.labels + functions.associate { it.name to it.entryPc }
            val signatures = functions.associate { it.name to it.format() }
            output(printer.disassembleBytes(assembly.program.toByteArray(), labels, signatures))
        } else {
            output(printer.disassemble(assembly.program))
        }
    }

    private fun listMethods(args: List<String>) {
        var receiver: String? = null
        var query: String? = null
        var json = false
        val options = args.iterator()
        while (options.hasNext()) {
            when (val option = options.next()) {
                "--jsonl" -> {
                    require(!json) { "Duplicate --jsonl" }
                    json = true
                }
                "--find" -> {
                    require(query == null && options.hasNext()) { "Expected one --find NAME" }
                    query = options.next()
                    require(query.isNotBlank() && !query.startsWith("--")) { "Expected --find NAME" }
                }
                else -> {
                    require(receiver == null && (option.equals("String", true) || option.equals("Array", true))) {
                        "Usage: vmp stdlib --methods [String|Array] [--find NAME] [--jsonl]"
                    }
                    receiver = option
                }
            }
        }
        val matches = VmsLibrary.methods.filter {
            (receiver == null || it.receiver.equals(receiver, true)) && it.name.contains(query.orEmpty(), true)
        }
        require(matches.isNotEmpty()) { "No method matching '$query'" }
        for (method in matches) {
            if (json) {
                output("""{"receiver":"${method.receiver}","name":"${method.name}","module":"${method.module}","signature":${VmDiagnostics.quote(method.signature)}}""")
            } else output("${method.module} ${method.signature}")
        }
    }

    private fun checkFiles(
        paths: List<String>, level: String? = null, artifactsOnly: Boolean = false,
        both: Boolean = false, limit: Int? = null, report: Boolean = false,
        diag: (String) -> Unit = diagnostics
    ) {
        require(paths.isNotEmpty() && paths.count { it == "-" } <= 1) {
            if (artifactsOnly) VmProtection.usage else usage
        }
        var failures = 0
        for (path in paths) {
            val file = File(path)
            var baseline: Int? = null
            var count: Int? = null
            var artifact: String? = null
            val error = try {
                if (both) {
                    require(path == "-" || isXyjPath(path)) { "--both requires XYJ source" }
                    val stdin = if (path == "-") generateSequence(input).joinToString("\n") else null
                    fun compileSize(optimize: Boolean): Int {
                        val compiler = VmCompiler(optimize)
                        val program = if (stdin == null) compiler.compile(file) else compiler.compile(stdin)
                        return program.size / 2
                    }
                    baseline = compileSize(false)
                    count = compileSize(true)
                } else if (artifactsOnly || file.extension.lowercase() in setOf("dex", "jar")) {
                    require(level == null) { "Optimization levels apply only to .xyj source" }
                    require(limit == null) { "--max-instructions requires a VM program" }
                    artifact = ArtifactFormat.check(file)
                } else {
                    count = load(path, "xyj", level).program.size / 2
                }
                if (count != null && limit != null && count > limit) {
                    "instructions=$count exceeds --max-instructions=$limit"
                } else null
            } catch (e: Exception) {
                if (e !is IllegalArgumentException && e !is java.io.IOException) throw e
                e.message ?: e.javaClass.simpleName
            }
            if (error != null) {
                diag("$path: $error")
                failures++
            }
            if (report) {
                output(buildString {
                    append("""{"path":${VmDiagnostics.quote(path)},"ok":${error == null}""")
                    if (limit != null) append(""","limit":$limit""")
                    if (count != null) append(""","instructions":$count""")
                    if (baseline != null) {
                        append(""","o0":$baseline""")
                        if (count != null) append(""","o1":$count,"delta":${count - baseline}""")
                    }
                    if (artifact != null) append(""","artifact":${VmDiagnostics.quote(artifact)}""")
                    if (error != null) append(""","error":${VmDiagnostics.quote(error)}""")
                    append('}')
                })
            } else if (error == null) {
                val detail = when {
                    artifact != null -> artifact
                    baseline != null && count != null -> "instructions O0=$baseline O1=$count delta=${count - baseline}"
                    else -> "instructions=$count"
                }
                output("OK $path $detail")
            }
        }
        require(failures == 0) { "$failures of ${paths.size} checks failed" }
    }

    private fun load(
        path: String, stdinType: String = "vmasm", level: String? = null, debug: Boolean = false, sandbox: Boolean = false,
        mapWarning: ((String) -> Unit)? = null
    ): VmAssembly {
        val file = File(path)
        fun source() = if (path == "-") generateSequence(input).joinToString("\n") else file.readText()
        val type = when {
            path == "-" -> stdinType
            isXyjPath(file.name) -> "xyj"
            else -> file.extension.lowercase()
        }
        require(level == null || type == "xyj") { "Optimization levels apply only to .xyj source" }
        return when (type) {
            "xyj" -> {
                val compiler = VmCompiler(optimize = if (level == null) !debug else level == "-O1")
                if (path == "-") compiler.compileWithSource(source()) else compiler.compileWithSource(file, debug)
            }
            "vmasm" -> {
                val text = source()
                val assembly = VmAssembler().assembleWithSource(text)
                if (debug) assembly.copy(sources = mapOf(null to text)) else assembly
            }
            "xyjar" -> if (sandbox) {
                VmArchive.read(file, VmOptions.SANDBOX_FILE_BYTES, VmOptions.SANDBOX_DECODED_WORDS).assembly
            } else VmArchive.read(file).assembly
            "vmp" -> {
                val bytes = if (sandbox) {
                    VmProgram.readFile(file, VmOptions.SANDBOX_FILE_BYTES, VmOptions.SANDBOX_DECODED_WORDS)
                } else {
                    VmProgram.readFile(file)
                }
                val program = VmProgram.fromByteArray(bytes)
                if (mapWarning != null) {
                    try {
                        return VmSourceMap.read(File("$path.map"), bytes, program)
                    } catch (error: Exception) {
                        if (error !is java.io.IOException && error !is IllegalArgumentException) throw error
                        mapWarning("Ignoring $path.map: ${error.message ?: "invalid data"}. Using instruction addresses.")
                    }
                }
                VmAssembly(program, emptyMap(), emptyList())
            }
            else -> throw IllegalArgumentException("Expected .xyj, .vmasm or .vmp input, or an .xyjar archive")
        }
    }

    private fun run(options: VmOptions, interactive: Boolean, diag: (String) -> Unit) {
        val path = requireNotNull(options.positional.firstOrNull()) { usage }
        require(!interactive || path != "-") { "debug needs a file because stdin is used for commands" }
        require("--xyj" !in options || path == "-") { "--xyj requires - as input" }
        val arguments = options.positional.drop(1)
        val separator = arguments.indexOf("--")
        val text = if (separator < 0) emptyList() else arguments.drop(separator + 1)
        val params = arguments.takeWhile { it != "--" }.map {
            requireNotNull(it.toIntOrNull()) { "Invalid integer argument '$it'" }
        }.toIntArray()
        val machine = options.machine()
        val vms = "--xyj" in options || isXyjPath(path)
        val level = options.level ?: if (vms && "--coverage" in options) "-O0" else null
        val testName = options["--test"]
        val suite = testName?.let {
            require(vms && arguments.isEmpty()) { "debug --test needs a .xyj file without arguments" }
            VmCompiler(optimize = level == "-O1").compileTests(File(path), debug = true).also {
                require(testName in it.names) { "Unknown test '$testName'" }
            }
        }
        val mapped = "--source-map" in options
        require(!mapped || path.endsWith(".vmp", true)) { "--source-map requires a .vmp file" }
        val assembly = suite?.code ?: load(path, if (vms) "xyj" else "vmasm", level, interactive, options.sandbox,
            if (mapped) diag else null)
        require("--coverage" !in options || assembly.sourceLines.isNotEmpty()) { "--coverage requires source lines" }
        val assigned = "--verify-assigned" in options
        val refs = "--verify-refs" in options
        if (assigned || refs || "--verify-locals" in options) {
            assembly.verifyStack(path, params.size, assigned, refs)
        } else if ("--verify" in options) {
            assembly.verifyStack(path)
        }
        options["--input"]?.let { File(it).bufferedReader(Charsets.UTF_8) }.use { data ->
            val read = {
                when {
                    data != null -> data.readLine()
                    interactive || path == "-" -> null
                    else -> input()
                }
            }
            options["--output"]?.let {
                val target = File(it)
                require(!target.exists()) { "Output already exists: $target" }
                Files.newBufferedWriter(target.toPath(), Charsets.UTF_8, CREATE_NEW)
            }.use { writer ->
                val write: (String) -> Unit = { line ->
                    if (writer == null) output(line) else {
                        writer.write(line)
                        writer.write("\n")
                        if (interactive) writer.flush()
                    }
                }
                val environment = options.environment(text, read, write)
                val session = suite?.session(checkNotNull(testName), machine, environment)
                    ?: machine.debug(assembly.program, params, environment)
                executeSession(session, assembly, path, interactive, options, diag)
            }
        }
    }

    private fun executeSession(
        session: VmSession, assembly: VmAssembly, path: String, interactive: Boolean, options: VmOptions,
        diag: (String) -> Unit
    ) {
        val coverage = if ("--coverage" in options) VmCoverage(assembly, path, detail = "--coverage-detail" in options) else null
        if (interactive || "--check-heap" in options) session.trackAllocations()
        val start = System.nanoTime()
        try {
            if (interactive) VmDebugger(input, output).debug(session, assembly)
            else {
                val value = coverage?.finish(session) ?: session.finish()
                if ("--check-heap" in options) session.checkHeap(assembly)
                if ("--quiet" !in options) output(value.toString())
            }
        } catch (e: Exception) {
            throw IllegalStateException(assembly.failure(session, path, e, "--trace" in options, options::limitSource), e)
        } finally {
            if ("--stats" in options) {
                val timing = if (interactive) "" else " elapsedNs=${System.nanoTime() - start}"
                diag(session.statsReport(timing))
            }
            coverage?.report(diag)
        }
    }
}
