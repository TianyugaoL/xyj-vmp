plugins {
    application
    kotlin("jvm") version "2.1.20"
}

application {
    mainClass.set("cn.xingyeji.vmp.MainKt")
}

group = "cn.xingyeji"
version = "1.0-SNAPSHOT"

tasks.jar {
    filePermissions { unix("644") }
    dirPermissions { unix("755") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val vmflowArchive = layout.buildDirectory.file("distributions/vmflow.xyjar")
val vmflow by tasks.registering(JavaExec::class) {
    group = "distribution"
    description = "Compile the XYJ control-flow analyzer"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass)
    inputs.dir("examples/vmflow").withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(vmflowArchive)
    args("compile", "examples/vmflow/main.xyj", vmflowArchive.get().asFile)
    doFirst {
        val output = vmflowArchive.get().asFile
        output.parentFile.mkdirs()
        check(!output.exists() || output.delete()) { "Cannot replace $output" }
    }
}

val linuxTar = tasks.register<Tar>("linuxTar") {
    group = "distribution"
    description = "Package the Unix launcher, runtime jars, examples and documentation"
    archiveClassifier.set("linux")
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    archiveExtension.set("tar.gz")
    filePermissions { unix("644") }
    dirPermissions { unix("755") }
    into("vmp") {
        from(tasks.named("startScripts")) {
            include("vmp")
            into("bin")
            filePermissions { unix("755") }
        }
        into("lib") { from(tasks.jar, configurations.runtimeClasspath) }
        from("examples") { into("examples") }
        from(vmflow) { into("examples/vmflow") }
        from("README.md")
        from("docs") {
            into("docs")
            include("*.md")
            // Source files are only available in a checkout. Keep the file names readable offline.
            filteringCharset = "UTF-8"
            filter { line: String ->
                line.replace("[AGENTS.md](../AGENTS.md)", "`AGENTS.md`")
                    .replace(Regex("""\[([^]]+)]\(\.\./src/[^)]+\)"""), "`$1`")
            }
        }
        from("tools") {
            include("BENCHMARK.md", "benchmark-samples.csv")
            into("tools")
        }
        from("tools/benchJava") {
            include("MethodBench.java", "VmpBench.java", "RuntimeBench.java", "NarrowBench.java")
            into("tools/benchJava")
        }
        from("tools/linux/smoke-linux.sh") {
            filePermissions { unix("755") }
        }
    }
}

repositories {
    google { content { includeModule("com.android.tools", "r8") } }
    // 国内镜像优先，官方仓库兜底
    maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
    mavenCentral()
}

val d8 by configurations.creating
val androidCompiler = "com.android.tools:r8:8.3.37"

dependencies {
    implementation("org.ow2.asm:asm-tree:9.7.1")
    implementation("org.smali:dexlib2:2.5.2")
    implementation("com.google.guava:guava:33.3.1-android")
    d8(androidCompiler)
    testImplementation(androidCompiler)
    testImplementation(kotlin("test"))
}

// Only the small integer interpreter is included in transformed files. D8 is a build tool.
val runtimeDex by tasks.registering(JavaExec::class) {
    val runtime = tasks.compileJava.flatMap {
        it.destinationDirectory.file("cn/xingyeji/vmp/vm/runtime/IntMethodVm.class")
    }
    val destination = layout.buildDirectory.dir("generated/method-runtime")
    inputs.file(runtime)
    outputs.dir(destination)
    classpath = d8
    mainClass.set("com.android.tools.r8.D8")
    doFirst {
        val dir = destination.get().asFile
        dir.mkdirs()
        args("--release", "--min-api", "21", "--thread-count", "1", "--output", dir, runtime.get().asFile)
    }
}

tasks.processResources {
    val release = project.version.toString()
    inputs.property("release", release)
    filesMatching("vmp/version.txt") { expand("release" to release) }
    from(runtimeDex) { into("vmp/runtime") }
}

tasks.compileTestJava {
    source("src/test/fixtures/Score.java", "src/test/fixtures/Functions.java")
}

tasks.register<JavaExec>("updateVmflowCatalog") {
    group = "development"
    description = "Regenerate the checked-in XYJ opcode catalog from VmCode"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("cn.xingyeji.vm.VmFlowCatalogTestKt")
}

tasks.test {
    inputs.dir("src/test/fixtures").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("examples").withPathSensitivity(PathSensitivity.RELATIVE)
    useJUnitPlatform()
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}
kotlin {
    jvmToolchain(17)
}

val linuxVerifier = layout.projectDirectory.file("tools/linux/verify-linux.py")
val linuxArchive = linuxTar.flatMap { it.archiveFile }

tasks.register<Exec>("checkLinuxArchive") {
    group = "verification"
    description = "Check Linux package contents, permissions and documentation without running Linux binaries"
    dependsOn(linuxTar)
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(python, linuxVerifier.asFile, "--archive-only", linuxArchive.get().asFile)
}

tasks.register<Exec>("verifyLinux") {
    group = "verification"
    description = "Run all tests, validate the extracted Linux package and write its SHA-256 checksum"
    dependsOn(tasks.test, linuxTar)
    val reports = tasks.test.flatMap { it.reports.junitXml.outputLocation }
    val jdk = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }
    doFirst {
        environment("JAVA_HOME", jdk.get().metadata.installationPath.asFile)
        commandLine("python3", linuxVerifier.asFile, linuxArchive.get().asFile, d8.asPath, reports.get().asFile)
    }
}
