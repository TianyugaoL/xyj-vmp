# Repository Guidelines

## Project Structure

VMP is a Kotlin/JVM integer stack machine. Start in
`src/main/kotlin/cn/xingyeji/vmp/`. `Main.kt` connects standard streams to
`cli/VmCli.kt`. Feature packages are `cli/`, `debug/`, `report/`, `protect/`, and
`vm/{model,runtime,assembly,source,compiler}/`. The compiler lives under
`vm/compiler/`, execution and debugging sessions under `vm/runtime/`, and the
binary format under `vm/model/`. See `docs/PROJECT_STRUCTURE.md` for the full
layout and dependency rules.

The embedded method interpreter lives in
`src/main/java/cn/xingyeji/vmp/vm/runtime/IntMethodVm.java`. Bundled XYJ
modules and editor tools live in `src/main/resources/vmp/`.

Tests live in `src/test/kotlin/cn/xingyeji/vm/` with inputs in
`src/test/fixtures/`. Keep runnable examples in `examples/` and project
modules beside their entry point, as in `examples/ledger/`. The Linux
package includes examples, `README.md`, `docs/*.md` and selected benchmark
files. Performance notes and scripts live in `tools/`.

## Development on a Phone

Prefer focused source inspection and diff review. Avoid starting Gradle,
compilers, benchmarks, or packaging for routine edits. When verification requires a build,
choose the smallest relevant task and limit worker concurrency. Report
which checks you skipped. Reuse existing build outputs when appropriate
and identify any changes they predate.

## Build and Test Commands

Use JDK 17 and the Gradle wrapper from the repository root. On Windows use
`.\gradlew.bat`. On Linux use `sh gradlew` if the wrapper lacks execute permission.

- `./gradlew test --tests 'cn.xingyeji.vm.FrameTest' --max-workers=1` runs one test class.
- `./gradlew test` runs the full suite.
- `./gradlew build` builds distributions and runs checks.
- `./gradlew installDist` creates the launcher in `build/install/vmp/bin/`.
- `./gradlew linuxTar` creates the Linux archive under `build/distributions/`.

## Coding Style

Follow the official Kotlin style configured in `gradle.properties`. Use
four spaces, PascalCase types, camelCase functions, and uppercase opcodes.
Keep types in their functional package; see `docs/PROJECT_STRUCTURE.md` before
moving or adding source files. Keep shell scripts and example sources
LF-terminated as specified in `.gitattributes`.

## Testing Guidelines

Use `kotlin.test` with JUnit Platform. Name classes by feature, such as
`HeapTest`, and methods by observable behavior. No numerical coverage
threshold is configured. For runtime optimizations, compare normal execution
with debugger execution, including results, counters, and fault snapshots.
For compiler changes, compare both optimization levels in `OptimizerTest`.

## Commits and Pull Requests

Follow the concise `(type) subject` style with
subjects such as `(fix) preserve stack on invalid store`. Describe the change,
link relevant issues, and list verification performed. Include sample CLI
output for visible changes and comparable measurements for performance claims.
