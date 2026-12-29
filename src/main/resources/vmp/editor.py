"""XYJ editor tools. Uses the same JVM and classpath as the parent launcher."""
import argparse
from functools import lru_cache
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit
from urllib.request import url2pathname

COMPILER = sys.argv[1:5]
IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z_0-9]*")
KEYWORDS = "public private import as fun const global struct class this enum lambda let val var return if else when for in while do switch case default break continue true false null Int String Bool Array Fn Long Float".split()


OPERATORS = re.compile(r"\?[.:]|!in\b|>>>=?|>>=?|<<=?|=>|->|[!<>=+*/%&|^-]=|&&|[|][|]|[+][+]|--|[=+*/%&|^?-]")
SPACED = {"?:", "=", "=>", "->", "==", "!=", "!in", "<=", "&&", "||", "*", "/", "%", "&", "|", "^", "?",
          "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=", ">>>="}


def literal_end(source, start):
    """Skip a complete literal, including quotes and nested braces inside templates."""
    template = source.startswith('f"', start)
    i = start + int(template)
    stack = [(source[i], source[i] == '"')]
    i += 1
    while i < len(source):
        ch = source[i]
        if ch == "\n":
            break
        close, formatted = stack[-1]
        if ch == close:
            stack.pop()
            if not stack:
                return i + 1
        elif close == "}":
            if ch == "{":
                stack.append(("}", False))
            elif source.startswith('f"', i):
                stack.append(('"', True))
                i += 1
            elif ch in "'\"":
                stack.append((ch, ch == '"'))
            elif source.startswith("/*", i):
                stack.append(("*/", False))
                i += 1
        elif close == "*/":
            if source.startswith("*/", i):
                stack.pop()
                i += 1
            elif source.startswith("/*", i):
                stack.append(("*/", False))
                i += 1
        elif ch == "\\":
            i += 1
        elif formatted and source.startswith("${", i):
            stack.append(("}", False))
            i += 1
        i += 1
    raise ValueError("Unterminated literal")


def pieces(source):
    """Group strings, character literals and nested comments as indivisible spans."""
    i = 0
    while i < len(source):
        start = i
        ch = source[i]
        if source.startswith("/*", i):
            depth = 1
            i += 2
            while depth and i < len(source):
                if source.startswith("/*", i):
                    depth += 1
                    i += 2
                elif source.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
            if depth:
                raise ValueError("Unterminated comment")
        elif ch == "#" or source.startswith("//", i):
            end = source.find("\n", i)
            i = end if end >= 0 else len(source)
        elif ch in "'\"" or source.startswith('f"', i):
            i = literal_end(source, i)
        else:
            operator = OPERATORS.match(source, i)
            i = operator.end() if operator else i + 1
        yield source[start:i]


def format_text(source):
    lines = []
    line = ""
    indent = parens = 0
    pending = False

    def flush():
        nonlocal line, pending
        if line:
            lines.append("    " * indent + line)
        line = ""
        pending = False

    # Preserve short, single-line Kotlin-style blocks and spaces between declarations.
    tokens = list(pieces(source.removeprefix("\ufeff")))
    def type_suffix(index):
        for j in range(index + 1, len(tokens)):
            token = tokens[j]
            if token == "\n" or not token.isspace():
                return token in ("=", ",", ")", ";", "{", "}", "\n") or token.startswith(">")
        return True

    # A subscript may contain both a ternary and a slice separator.
    slices = set()
    brackets = []
    for i, token in enumerate(tokens):
        if token in ("[", "(", "{"):
            brackets.append([token, 0])
        elif token in ("]", ")", "}") and brackets:
            brackets.pop()
        elif brackets and brackets[-1][0] == "[":
            if token == "?":
                brackets[-1][1] += 1
            elif token == ":":
                if brackets[-1][1]:
                    brackets[-1][1] -= 1
                else:
                    slices.add(i)

    inline = set()
    start = None
    for i, token in enumerate(tokens):
        if token == "{":
            start = i
        elif token == "}" and start is not None:
            inline.update((start, i))
            start = None
        elif token in ("\n", ";") or "\n" in token:
            start = None

    for i, token in enumerate(tokens):
        if token == "\n":
            if i and tokens[i - 1] == "\n" and lines and lines[-1]:
                lines.append("")
            flush()
        elif i in inline:
            line += (" " if line else "") + token
            pending = token == "{"
        elif token.isspace():
            pending = not (line.endswith(":") and i - 1 in slices)
        elif token == "{":
            line += (" " if line else "") + token
            flush()
            indent += 1
        elif token == "}":
            flush()
            indent -= 1
            if indent < 0:
                raise ValueError("Unbalanced braces")
            line = "}"
        elif token == ";":
            line += token
            if not parens:
                flush()
            else:
                pending = True
        elif token == "?" and line and (line[-1].isalnum() or line.endswith((">", "_"))) and type_suffix(i):
            line += "?"
            pending = False
        elif token in SPACED or (token in ("+", "-") and line and
                                 line[-1] not in "(,[=+*/%:?!~-<>&|^" and
                                 not re.search(r"(?:\breturn|[0-9][eE])$", line)):
            line += (" " if line else "") + token
            pending = True
        elif i in slices:
            line += ":"
            pending = False
        elif token in (",", ":"):
            if token == ":" and "?" in line and pending:
                line += " "
            line += token
            pending = True
        else:
            if line == "}" and token not in (")", "]", ".", "[", "("):
                flush()
            if token == "(":
                parens += 1
                if re.search(r"\b(if|for|while|switch|when)$", line) or line in ("val", "var", "let", "const"):
                    pending = True
            elif token == ")":
                parens -= 1
            if pending and line and token not in ")]" and not line.endswith(("(", "[")):
                line += " "
            line += token
            pending = False
    flush()
    if indent or parens:
        raise ValueError("Unbalanced delimiters")
    return "\n".join(lines).rstrip("\n") + "\n"


def fmt():
    parser = argparse.ArgumentParser(prog="vmp fmt")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--check", action="store_true")
    modes.add_argument("--write", action="store_true")
    parser.add_argument("file")
    args = parser.parse_args(sys.argv[6:])
    path = Path(args.file) if args.file != "-" else None
    if path and path.suffix.lower() != ".xyj":
        parser.error("Expected .xyj source")
    original = path.read_bytes().decode() if path else sys.stdin.read()
    formatted = format_text(original.replace("\r\n", "\n").replace("\r", "\n"))
    if args.check:
        if formatted != original:
            raise ValueError("Formatting required")
    elif args.write:
        if not path or path.is_symlink():
            parser.error("--write requires a regular source file")
        if formatted != original:
            with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
                temp = Path(stream.name)
                stream.write(formatted.encode())
            try:
                temp.chmod(path.stat().st_mode & 0o777)
                os.replace(temp, path)
            finally:
                temp.unlink(missing_ok=True)
    else:
        sys.stdout.write(formatted)


def send(message):
    body = json.dumps({"jsonrpc": "2.0", **message}).encode()
    sys.stdout.buffer.write(f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
    sys.stdout.buffer.flush()


def span(row, col, size):
    return {"start": {"line": row, "character": col}, "end": {"line": row, "character": col + size}}


def utf16(text):
    return len(text.encode("utf-16-le")) // 2


def local_path(uri):
    return Path(url2pathname(urlsplit(uri).path))


def diagnostics(uri, source, imports, root, declarations):
    result = subprocess.run(COMPILER + ["--diagnostics=jsonl", "check-buffer", local_path(uri), "--symbols", root], input=source, capture_output=True,
                            encoding="utf-8", timeout=20)
    # The compiler resolves paths, aliases and visibility even while the body is incomplete.
    for line in result.stdout.splitlines():
        if line.startswith("@\t"):
            _, kind, start_row, start_col, row, column, name = line.split("\t")
            declarations.append((kind, int(start_row) - 1, int(start_col) - 1, int(row) - 1, int(column) - 1, name))
            continue
        visible, target, row, column, name = line.split("\t")
        imports[visible] = {"uri": target, "range": span(int(row) - 1, int(column) - 1, len(name))}
    if result.returncode == 0:
        return []
    try:
        issue = json.loads(result.stderr)
    except json.JSONDecodeError:
        issue = {"message": result.stderr.strip()}
    message = issue["message"]
    if "Missing fun main in entry file" in message or "No test_ functions" in message:
        return []
    row, col = issue.get("line", 1) - 1, issue.get("column", 1) - 1
    return [{"range": span(row, col, 1), "severity": 1, "source": "xyj",
             "code": issue.get("code", "VMP_COMPILE"), "message": message}]


def symbols(source, declarations, position=None):
    kinds = {"class": 5, "struct": 23, "enum": 10, "fun": 12, "let": 13, "var": 13, "val": 14, "const": 14, "global": 13}
    lines = source.split("\n")
    scopes = [{}]
    visible = None
    for kind, start_row, start_col, row, col, name in declarations:
        before = position is None or (row, col) <= (position["line"], position["character"])
        if not before and visible is None:
            visible = scopes.copy()
        if kind == "{":
            scopes.append({})
        elif kind == "}":
            if len(scopes) > 1:
                scopes.pop()
        elif position is None or len(scopes) == 1 or before:
            bounds = span(row, col, utf16(name))
            text = lines[start_row].encode("utf-16-le")[2 * start_col:].decode("utf-16-le")
            detail = re.split(r"[;{]", text, 1)[0].strip()
            item = {"name": name, "kind": kinds[kind], "range": bounds, "selectionRange": bounds, "detail": detail}
            if position is None:
                yield item
            else:
                scopes[-1][name] = item
    if position is not None:
        for scope in reversed(visible or scopes):
            yield from scope.values()


@lru_cache(maxsize=1)
def default_functions():
    catalog = subprocess.run(COMPILER + ["stdlib", "--defaults"], capture_output=True, encoding="utf-8", timeout=20)
    return catalog.stdout.splitlines() if catalog.returncode == 0 else []


@lru_cache(maxsize=1)
def method_catalog():
    result = subprocess.run(COMPILER + ["stdlib", "--methods", "--jsonl"], capture_output=True,
                            encoding="utf-8", timeout=20)
    return [json.loads(line) for line in result.stdout.splitlines()] if result.returncode == 0 else []


def class_methods(prefix, entries, declarations, lines, position):
    receiver = re.search(r"\b([A-Za-z_]\w*)\s*\??\.\s*\w*$", prefix)
    if not receiver:
        return {}
    value = receiver[1]
    owner = None
    if value != "this":
        detail = next((item["detail"] for item in entries if item["name"] == value), "")
        binding = re.match(r"(?:val|var|let|const)\s+\w+\s*(?::\s*(\w+)|=\s*(\w+)\s*\()", detail)
        if not binding:
            return {}
        owner = binding[1] or binding[2]

    # Compiler events exclude comments and string literals. Scan the entire
    # class so this. also sees methods declared below the cursor.
    methods = {}
    active = pending = None
    depth = 0
    for kind, start_row, start_col, row, col, name in declarations:
        before = (row, col) <= (position["line"], position["character"])
        if kind == "{":
            if depth == 0:
                active, pending = pending, None
                if before and value == "this":
                    owner = active
            depth += 1
        elif kind == "}":
            depth = max(0, depth - 1)
            if depth == 0:
                active = None
                if before and value == "this":
                    owner = None
        elif depth == 0 and kind in ("class", "fun", "struct", "enum"):
            pending = name if kind == "class" else None
        elif depth == 1 and active and kind == "fun":
            text = lines[start_row].encode("utf-16-le")[2 * start_col:].decode("utf-16-le")
            detail = re.split(r"[;{]", text, 1)[0].strip()
            methods.setdefault(active, {})[name] = (detail, span(row, col, utf16(name)))
    return methods.get(owner, {})


def receiver_methods(prefix, entries):
    # Use only simple expressions and visible declarations. Keep general completion
    # available for calls or chains that require the compiler's type inference.
    receiver = re.search(r'(?P<value>"(?:[^"\\]|\\.)*"|\b[A-Za-z_]\w*)\s*\??\.\s*\w*$', prefix)
    if not receiver:
        return None
    value = receiver["value"]
    if value.startswith('"'):
        kind = "String"
    else:
        declaration = next((item["detail"] for item in entries if item["name"] == value), "")
        typed = re.match(r"(?:val|var|let|const|global)\s+\w+\s*:\s*(String\b|Array\s*<[^=]+?>\??\s*(?==|$))", declaration)
        if typed:
            kind = re.sub(r"\s+", "", typed[1]).removesuffix("?")
        elif re.fullmatch(r'(?:val|var|let|const)\s+\w+\s*=\s*"(?:[^"\\]|\\.)*"', declaration):
            kind = "String"
        else:
            return None
    result = {}
    for method in method_catalog():
        if kind.split("<")[0] != method["receiver"]:
            continue
        signature = method["signature"]
        if kind.startswith("Array<"):
            owner, _, rest = signature.partition(".")
            if owner == "Array<T>":
                signature = re.sub(r"\bT\b", lambda _: kind[6:-1], signature)
            elif owner == "Array":
                signature = kind + "." + rest
            elif owner != kind:
                continue
        result.setdefault(method["name"], []).append(signature)
    if not result:
        return None
    result["length" if kind == "String" else "size"] = ["Int"]
    result["indices"] = ["Index range"]
    return {name: "\n".join(details) for name, details in result.items()}


def answer(method, params, documents):
    if method == "initialize":
        return {"capabilities": {"textDocumentSync": 1, "hoverProvider": True, "definitionProvider": True,
                                 "documentSymbolProvider": True, "documentFormattingProvider": True,
                                 "completionProvider": {"triggerCharacters": ["."]}}}
    if method == "shutdown":
        return None
    if method not in {"textDocument/" + suffix for suffix in
                      ("didOpen", "didChange", "didClose", "hover", "definition", "documentSymbol", "formatting", "completion")}:
        raise KeyError(method)
    doc = params["textDocument"]
    uri = doc["uri"]
    if method in ("textDocument/didOpen", "textDocument/didChange", "textDocument/didClose"):
        if method.endswith("Close"):
            documents.pop(uri, None)
            issues = []
        else:
            source = doc["text"] if method.endswith("Open") else params["contentChanges"][-1]["text"]
            imports = {}
            path = local_path(uri)
            # Inherit only a root that has already resolved this file as a dependency.
            root = next((base for _, refs, base, _ in documents.values()
                         if any(local_path(ref["uri"]) == path for ref in refs.values())), path.parent)
            declarations = []
            documents[uri] = source, imports, root, declarations
            issues = diagnostics(uri, source, imports, root, declarations)
        send({"method": "textDocument/publishDiagnostics", "params": {"uri": uri, "diagnostics": issues}})
        return None
    source, imports, _, declarations = documents[uri]
    lines = source.split("\n")
    if method.endswith("/formatting"):
        bounds = span(0, 0, 0)
        bounds["end"] = {"line": len(lines) - 1, "character": utf16(lines[-1])}
        return [{"range": bounds, "newText": format_text(source)}]
    entries = list(symbols(source, declarations, params.get("position")))
    if method.endswith("/documentSymbol"):
        return entries
    if method.endswith("/completion"):
        if "position" in params:
            pos = params["position"]
            prefix = lines[pos["line"]].encode("utf-16-le")[:2 * pos["character"]].decode("utf-16-le", "ignore")
            module = re.search(r"\b([A-Za-z_]\w*)\.\w*$", prefix)
            if module:
                members = [key.split(".")[1] for key in imports if key.startswith(module[1] + ".")]
                if members:
                    return [{"label": key} for key in members]
            members = class_methods(prefix, entries, declarations, lines, pos)
            if members:
                return [{"label": key, "detail": item[0]} for key, item in members.items()]
            methods = receiver_methods(prefix, entries)
            if methods:
                return [{"label": name, "detail": detail} for name, detail in methods.items()]
        names = KEYWORDS + ["it", "size", "length", "indices", "!in", "until", "downTo", "step", "isEmpty", "isNotEmpty"]
        names += [key.split(".")[0] for key in imports]
        names += [item["name"] for item in entries] + default_functions()
        return [{"label": key} for key in dict.fromkeys(names)]
    pos = params["position"]
    text = lines[pos["line"]]
    match = next((m for m in IDENTIFIER.finditer(text)
                  if utf16(text[:m.start()]) <= pos["character"] <= utf16(text[:m.end()])), None)
    if not match:
        return None
    word = match[0]
    members = class_methods(text[:match.end()], entries, declarations, lines, pos)
    if word in members:
        detail, bounds = members[word]
        if method.endswith("/hover"):
            return {"contents": {"kind": "plaintext", "value": detail}}
        return {"uri": uri, "range": bounds}
    if method.endswith("/hover"):
        methods = receiver_methods(text[:match.end()], entries)
        if methods and word in methods:
            return {"contents": {"kind": "plaintext", "value": methods[word]}}
    module = re.search(r"\b([A-Za-z_]\w*)\.\s*$", text[:match.start()])
    if module:
        word = module[1] + "." + word
    for item in entries:
        if item["name"] == word:
            if method.endswith("/hover"):
                return {"contents": {"kind": "plaintext", "value": item["detail"]}}
            return {"uri": uri, "range": item["range"]}
    location = imports.get(word)
    if location:
        if method.endswith("/definition"):
            return location
        target = location["uri"]
        content = documents[target][0] if target in documents else local_path(target).read_text(encoding="utf-8-sig")
        line = content.splitlines()[location["range"]["start"]["line"]]
        return {"contents": {"kind": "plaintext", "value": line.strip()}}
    return None


def serve():
    stream = sys.stdin.buffer
    documents = {}
    shutdown = False
    while True:
        headers = {}
        while True:
            line = stream.readline()
            if not line:
                return
            if not line.strip():
                break
            key, _, value = line.partition(b":")
            headers[key.lower()] = value.strip()
        length = int(headers[b"content-length"])
        if not 0 <= length <= 16 * 1024 * 1024:
            raise ValueError("Invalid LSP frame")
        message = json.loads(stream.read(length))
        method = message.get("method")
        if method == "exit":
            sys.exit(0 if shutdown else 1)
        if method == "shutdown":
            shutdown = True
        try:
            result = answer(method, message.get("params") or {}, documents)
            response = {"result": result}
        except KeyError:
            response = {"error": {"code": -32601, "message": "Unknown request"}}
        except (OSError, ValueError, IndexError, TypeError, subprocess.TimeoutExpired) as error:
            response = {"error": {"code": -32602, "message": str(error)}}
        if "id" in message:
            send({"id": message["id"], **response})


if __name__ == "__main__":
    try:
        fmt() if sys.argv[5] == "fmt" else serve()
    except (OSError, ValueError) as error:
        sys.exit(f"vmp: {error}")
