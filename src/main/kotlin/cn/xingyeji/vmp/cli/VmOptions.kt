package cn.xingyeji.vmp.cli

import cn.xingyeji.vmp.vm.runtime.VmEnvironment
import cn.xingyeji.vmp.vm.runtime.VmMachine

/** Options shared by the run, debug and test commands. Stop parsing at the first path. */
internal class VmOptions(command: String, args: List<String>) {
    private val options = mutableMapOf<String, String>()
    val level: String?
    val positional: List<String>

    init {
        val flags = when (command) {
            "test" -> setOf("--list", "--fail-fast", "--verbose", "--check-heap", "--coverage", "--coverage-detail")
            "run" -> setOf(
                "--quiet", "--xyj", "--check-heap", "--coverage", "--coverage-detail", "--trace",
                "--verify", "--verify-locals", "--verify-assigned", "--verify-refs"
            )
            else -> setOf("--trace")
        } + (if (command == "test") emptySet() else setOf("--source-map")) + setOf("--stats", "--stats-detail", "--sandbox")
        val values = when (command) {
            "test" -> setOf("--filter", "--exact", "--exclude", "--min-coverage")
            "debug" -> setOf("--output", "--test")
            else -> setOf("--output")
        } + setOf("--input", "--diagnostics")
        val limits = setOf("--timeout-ms", "--max-steps", "--stack-size", "--max-depth", "--heap-size")
        var index = 0
        var optimization: String? = null
        while (index < args.size && (args[index].startsWith("--") || args[index].startsWith("-O"))) {
            val token = args[index++]
            if (token == "--") break
            if (token.startsWith("-O")) {
                require(optimization == null && (token == "-O0" || token == "-O1")) { "Choose -O0 or -O1 once" }
                optimization = token
                continue
            }
            val name = token.substringBefore('=')
            require(name in limits || name in flags || name in values) { "Unknown option $name for $command" }
            require(name !in options) { "Duplicate option $name" }
            if (name in flags) {
                require(token == name) { "$name takes no value" }
                options[name] = ""
                continue
            }
            val value = if ('=' in token) token.substringAfter('=') else args.getOrNull(index++)
            require(!value.isNullOrEmpty() && ('=' in token || !value.startsWith("--"))) { "Missing value for $name" }
            if (name == "--max-steps") {
                require((value.toLongOrNull() ?: 0L) > 0) { "$name requires a positive Long" }
            } else if (name in limits) {
                require((value.toIntOrNull() ?: 0) > 0) { "$name requires a positive Int" }
            }
            options[name] = value
        }
        require("--exact" !in options || "--filter" !in options) { "Choose --exact or --filter" }
        options["--min-coverage"]?.let {
            require(it.toIntOrNull() in 0..100) { "--min-coverage requires an integer from 0 to 100" }
            require("--list" !in options) { "--min-coverage cannot be used with --list" }
            options["--coverage"] = ""
        }
        options["--diagnostics"]?.let {
            require(it == "text" || it == "jsonl") { "--diagnostics requires 'text' or 'jsonl'" }
        }
        if ("--coverage-detail" in options) options["--coverage"] = ""
        if ("--stats-detail" in options) options["--stats"] = ""
        level = optimization
        positional = args.drop(index)
    }

    operator fun contains(name: String) = name in options
    operator fun get(name: String): String? = options[name]

    val sandbox get() = "--sandbox" in options

    fun limitSource(option: String) = when {
        option in options -> "explicit"
        sandbox -> "sandbox"
        else -> "automatic"
    }

    fun machine() = VmMachine.withLimits(
        options["--max-steps"]?.toLong() ?: SANDBOX_STEPS.takeIf { sandbox },
        options["--stack-size"]?.toInt() ?: SANDBOX_STACK.takeIf { sandbox },
        options["--max-depth"]?.toInt() ?: SANDBOX_DEPTH.takeIf { sandbox }
    )

    fun environment(arguments: List<String>, read: () -> String?, write: (String) -> Unit): VmEnvironment {
        val limit = options["--heap-size"]?.toInt()
        val capacity = limit ?: if (sandbox) SANDBOX_HEAP else VmEnvironment.automaticHeapSize()
        return VmEnvironment(arguments, capacity, read, write).apply {
            detailedStats = "--stats-detail" in options
            timeoutMs = options["--timeout-ms"]?.toInt()
            adaptiveHeap = limit == null && !sandbox
        }
    }

    companion object {
        const val SANDBOX_STEPS = 10_000_000L
        const val SANDBOX_STACK = 65_536
        const val SANDBOX_DEPTH = 8_192
        const val SANDBOX_HEAP = 1_048_576
        const val SANDBOX_FILE_BYTES = 16L * 1024 * 1024
        const val SANDBOX_DECODED_WORDS = 2 * 1024 * 1024
    }
}
