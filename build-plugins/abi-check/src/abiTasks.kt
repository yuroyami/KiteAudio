/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.buildplugins.abi

import org.jetbrains.amper.plugins.CompilationArtifact
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Input
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import org.jetbrains.kotlin.abi.tools.AbiFilters
import org.jetbrains.kotlin.abi.tools.AbiTools
import org.jetbrains.kotlin.abi.tools.KlibDump
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.createParentDirectories
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.Path
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.io.path.writeText

/** Writes the JVM ABI dump of the module's compiled classes, in the same format as the Kotlin Gradle plugin. */
@TaskAction
fun dumpJvmAbi(
    @Input classes: CompilationArtifact,
    @Output dumpFile: Path,
) = dumpClasses(classes.artifact, dumpFile)

/**
 * Writes the ABI dump of the module's Android classes, or an empty file when [enabled] is false.
 * The toolchain gives a plugin the JVM classes only, so this compiles the Android ones in a toolchain
 * process of its own. That process needs a build folder of its own too: this one belongs to the running build.
 */
@TaskAction(ExecutionAvoidance.Disabled)
fun dumpAndroidAbi(
    moduleName: String,
    enabled: Boolean,
    // A String, not an @Input Path: the project folder holds this task's own output.
    projectDir: String,
    @Output dumpFile: Path,
) {
    if (!enabled) {
        dumpFile.createParentDirectories().writeText("")
        return
    }
    val buildDir = Path(projectDir, "build", "abi-android", moduleName)
    val windows = System.getProperty("os.name").startsWith("Windows")
    val process = ProcessBuilder(
        Path(projectDir, if (windows) "kotlin.bat" else "kotlin").toString(),
        "task", ":$moduleName:compileAndroidRelease", "--build-dir=$buildDir",
    ).directory(Path(projectDir).toFile()).redirectErrorStream(true).start()
    process.outputStream.close()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "The Android classes of $moduleName do not compile.\n$output" }
    val classes = buildDir.resolve("artifacts/CompiledJvmArtifact/${moduleName}androidrelease")
    check(classes.exists()) { "The toolchain wrote no Android classes of $moduleName to $classes." }
    dumpClasses(classes, dumpFile)
}

private fun dumpClasses(directory: Path, dumpFile: Path) {
    val classFiles = directory.walk()
        .filter { it.isRegularFile() && it.extension == "class" }
        .map { it.toFile() }
        .sortedBy { it.path }
        .toList()
    val dump = StringBuilder()
    AbiTools.getInstance(AbiTools::class.java.classLoader).printJvmDump(dump, classFiles, AbiFilters.EMPTY)
    dumpFile.createParentDirectories().writeText(dump)
}

/** Fails when the built JVM dump, or the Android one if [android] is set, differs from the committed one. Line endings are ignored. */
@TaskAction
fun checkJvmAbi(
    moduleName: String,
    @Input builtDump: Path,
    // The committed dump is a baseline: reading it must not make `update` run first.
    @Input(inferTaskDependency = false) committedDump: Path,
    android: Boolean,
    @Input builtAndroidDump: Path,
    @Input(inferTaskDependency = false) committedAndroidDump: Path,
) {
    compareDumps(moduleName, builtDump, committedDump, "updateAbi")
    if (android) compareDumps(moduleName, builtAndroidDump, committedAndroidDump, "updateAndroidAbi")
}

/** Fails when the built klib dump differs from the committed one. Line endings are ignored. */
@TaskAction(ExecutionAvoidance.Disabled)
fun checkKlibAbi(
    moduleName: String,
    @Input builtDump: Path,
    @Input(inferTaskDependency = false) committedDump: Path,
) = compareDumps(moduleName, builtDump, committedDump, "updateKlibAbi")

private fun compareDumps(moduleName: String, builtDump: Path, committedDump: Path, updateCommand: String) {
    check(committedDump.exists()) {
        "No ABI dump at $committedDump. Run `./kotlin do $updateCommand -m $moduleName` to create it."
    }
    val expected = committedDump.readText().lines()
    val actual = builtDump.readText().lines()
    if (expected == actual) return
    val diff = AbiTools.getInstance(AbiTools::class.java.classLoader)
        .filesDiff(committedDump.toFile(), builtDump.toFile())
    error(
        "The public API of $moduleName changed.\n$diff\n\n" +
            "If the change is intended, run `./kotlin do $updateCommand -m $moduleName` and commit the dump."
    )
}

/** Overwrites the committed dump with the built one. */
@TaskAction
fun updateJvmAbi(
    @Input builtDump: Path,
    @Output committedDump: Path,
) {
    builtDump.copyTo(committedDump.createParentDirectories(), overwrite = true)
}

/** Overwrites the committed Android dump with the built one, in a module that has one. */
@TaskAction
fun updateAndroidAbi(
    moduleName: String,
    android: Boolean,
    @Input builtDump: Path,
    @Output committedDump: Path,
) {
    if (android) updateJvmAbi(builtDump, committedDump) else println("$moduleName has no Android ABI dump.")
}

/**
 * Writes the merged klib ABI dump of [platforms], in the same format as the Kotlin Gradle plugin.
 * No plugin reference gives the klibs, so this reads them from the build folder: run `./kotlin build` first.
 */
@TaskAction(ExecutionAvoidance.Disabled)
fun dumpKlibAbi(
    moduleName: String,
    platforms: List<String>,
    // A String, not an @Input Path: the build folder holds this task's own output.
    buildDir: String,
    @Output dumpFile: Path,
) {
    val tools = AbiTools.getInstance(AbiTools::class.java.classLoader)
    val merged: KlibDump = tools.createKlibDump()
    for (platform in platforms) {
        val task = platform.replaceFirstChar { it.uppercase() }
        // Native platforms compile a debug and a release klib with the same API. Web platforms compile one.
        // The publish workflow compiles only the release klibs.
        val klib = listOf("Debug", "Release", "").map { "_${moduleName}_compile$task$it" }
            .map { Path(buildDir, "tasks", it, "$moduleName.klib") }
            .firstOrNull { it.exists() }
            ?: error("No $platform klib of $moduleName. Run `./kotlin build -p $platform` first.")
        val dump = tools.extractKlibAbi(klib.toFile())
        println("$platform: ${dump.targets}")
        merged.merge(dump)
    }
    merged.print(dumpFile.createParentDirectories().toFile())
}
