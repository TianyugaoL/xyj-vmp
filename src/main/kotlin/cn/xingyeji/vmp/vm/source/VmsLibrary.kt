package cn.xingyeji.vmp.vm.source

internal object VmsLibrary {
    val defaultBuiltins = listOf(
        "arrayOf", "println", "tabulate", "len", "alloc", "readln", "readlnOrNull", "print",
        "writeln", "assert", "assertEq", "assertNe", "assertArrayEq", "argc", "arg", "free"
    )

    // count(array, value) already belongs to std:array. Keep predicate calls separate.
    val arrayExtensions = mapOf(
        "map" to "map", "mapIndexed" to "mapIndexed", "filter" to "filter",
        "fold" to "fold", "any" to "any", "all" to "all",
        "sum" to "sum", "sumOf" to "sumOf", "count" to "countWhere"
    ) + listOf(
        "joinText", "take", "drop", "takeLast", "dropLast", "reversed", "indexOfFirst", "indexOfLast",
        "none", "takeWhile", "dropWhile", "filterIndexed", "filterNot", "foldIndexed",
        "reduce", "zipWith", "chunked", "windowed",
        "sortedBy", "sortedByDescending", "sorted", "sortedDescending", "isSortedBy",
        "lowerBoundBy", "upperBoundBy", "lowerBound", "upperBound", "minMaxOf",
        "minBy", "maxBy", "getOr", "firstOr", "lastOr", "splitAt", "span", "partition"
    ).associateWith { it }

    val stringExtensions = listOf(
        "startsWith", "endsWith", "find", "findFrom", "contains", "countMatches", "replaceAll",
        "repeatText", "compareText", "trim", "lowerAscii", "upperAscii", "isInt", "parseInt", "split",
        "isBlank", "isNotBlank", "trimStart", "trimEnd", "removePrefix", "removeSuffix", "findLast",
        "substringBefore", "substringAfter", "substringBeforeLast", "substringAfterLast", "replaceFirst",
        "parseIntOr", "reversedText", "padStart", "padEnd", "splitText", "words", "lines"
    ).associateWith { it }

    val extensionTargets = (arrayExtensions.values + stringExtensions.values).toSet()

    // Used by both import discovery and code generation. count() { ... } has a predicate.
    fun isLengthCall(tokens: List<Token>, member: Int): Boolean {
        val name = tokens[member].text
        if (name != "count" && name != "isEmpty" && name != "isNotEmpty") return false
        if (tokens.getOrNull(member + 1)?.text != "(" || tokens.getOrNull(member + 2)?.text != ")") return false
        val next = tokens.getOrNull(member + 3)
        return name != "count" || next?.text != "{" || next.line != tokens[member + 2].line
    }

    val modules = listOf("std:math", "std:array", "std:text", "std:deque", "std:map", "std:csv", "std:functional")

    // Only bundled resources are shared. Keep tokenization lazy even when listing the catalog.
    private class Module(val name: String) {
        val source by lazy {
            val path = "/vmp/stdlib/${name.substringAfter(':')}.xyj"
            val stream = checkNotNull(javaClass.getResourceAsStream(path)) { "Missing resource $path" }
            stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val tokens by lazy { tokenize(source, name) }
        val signatures by lazy {
            source.lineSequence()
                .filter { it.startsWith("fun ") && !it.startsWith("fun _") }
                .map { it.substringBefore('{').trimEnd() }
                .toList()
        }
    }

    private val bundled = modules.associateWith(::Module)

    fun tokens(module: String, sources: MutableMap<String?, String>?): List<Token> {
        val resource = bundled.getValue(module)
        sources?.put(module, resource.source)
        return resource.tokens
    }

    fun signatures(module: String): List<String> =
        requireNotNull(bundled[module]) { "Unknown library '$module'" }.signatures

    // These legacy functions construct strings from raw arrays, including empty arrays.
    // Describe these results at the call boundary without changing the representation.
    fun legacyResult(module: String?, qualifiedName: String): String? {
        if (module !in modules) return null
        val name = qualifiedName.substringAfterLast('.').removePrefix("builtin@")
        if (providers[name] != module) return null
        return when (name) {
            "split", "splitText", "words", "lines" -> "Array<String>"
            "joinText", "padStart", "padEnd" -> "String"
            "join", "repeatText", "replaceAll", "toText", "csvQuote", "csvFormat" -> "String"
            else -> null
        }
    }

    data class Method(val receiver: String, val name: String, val module: String, val signature: String)

    private val arrayQuery = Regex("""(?i:Array)<([A-Za-z_][A-Za-z_0-9]*)>""")
    private val elementParameter = Regex("""\bT\b""")

    fun methodsFor(receiver: String?): List<Method> {
        if (receiver == null) return methods
        if (receiver.equals("Array", true) || receiver.equals("String", true)) {
            return methods.filter { it.receiver.equals(receiver, true) }
        }
        val element = requireNotNull(arrayQuery.matchEntire(receiver)) {
            "Expected String, Array or Array<Type> (for example Array<Int>)"
        }.groupValues[1]
        val concrete = "Array<$element>"
        return methods.mapNotNull { method ->
            if (method.receiver != "Array") return@mapNotNull null
            val signature = when (method.signature.substringBefore('.')) {
                "Array" -> concrete + method.signature.removePrefix("Array")
                "Array<T>" -> elementParameter.replace(method.signature, element)
                concrete -> method.signature
                else -> return@mapNotNull null
            }
            method.copy(receiver = concrete, signature = signature)
        }
    }

    // Bundled extension declarations have a single-line signature. Their first
    // parameter is the receiver and the remaining parameters keep their source spelling.
    val methods: List<Method> by lazy {
        buildList {
            for ((receiver, extensions) in listOf("String" to stringExtensions, "Array" to arrayExtensions)) {
                for (name in listOf("count", "isEmpty", "isNotEmpty")) {
                    val result = if (name == "count") "Int" else "Bool"
                    add(Method(receiver, name, "builtin", "$receiver.$name(): $result"))
                }
                for ((name, function) in extensions) {
                    val module = providers.getValue(function)
                    val declaration = signatures(module).single {
                        it.removePrefix("fun ").substringBefore('(').substringBefore('<') == function
                    }
                    val params = declaration.substringAfter('(').substringBeforeLast(')')
                    val owner = if (function == "sum") "Array<Int>" else params.substringBefore(',').substringAfter(": ")
                    val args = params.substringAfter(',', "").trimStart()
                    val result = legacyResult(module, function) ?: declaration.substringAfterLast("): ")
                    add(Method(receiver, name, module, "$owner.$name($args): $result"))
                }
            }
        }.sortedWith(compareBy(Method::receiver, Method::name))
    }

    // Only public functions are available without an import. Keep the CLI catalog and lookup in sync.
    val providers: Map<String, String> by lazy {
        buildMap {
            for (module in modules) for (signature in signatures(module)) {
                val name = signature.removePrefix("fun ").substringBefore('(').substringBefore('<')
                check(put(name, module) == null) { "Ambiguous standard function '$name'" }
            }
        }
    }
}
