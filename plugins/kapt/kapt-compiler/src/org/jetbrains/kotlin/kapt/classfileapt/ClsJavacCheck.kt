/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import org.jetbrains.kotlin.kapt.base.KaptFlag
import org.jetbrains.kotlin.kapt.base.KaptOptions
import org.jetbrains.kotlin.kapt.base.util.KaptLogger
import org.jetbrains.kotlin.kapt.base.util.info
import java.io.File
import java.net.URI
import java.net.URLClassLoader
import java.util.zip.ZipFile

/**
 * Whether a processor needs javac, so that annotation processing over classfiles falls back to current KAPT (Java stubs and javac). A
 * processor needs javac if a class of the classpath entry (jar or directory) that defines it references javac's own API
 * (`com.sun.source`, `com.sun.tools.javac`). The entry is found through the processors' class loader; no class is loaded. Only the
 * defining entries are read, not what the processors reach: Dagger reaches google-java-format, which uses javac's parser.
 */
internal object ClsJavacCheck {
    private const val SERVICE_FILE = "META-INF/services/javax.annotation.processing.Processor"
    private val JAVAC_PACKAGES = listOf("com/sun/source/", "com/sun/tools/javac/")

    /**
     * The stub task's check: returns true if a processor needs javac, logging each such processor and the check's time. Fails (returns
     * null after logging an error) if the stubs directory holds the outputs of a previous run that decided otherwise: an incremental run
     * would write Java stubs or origin files for the recompiled classes only.
     */
    fun needsJavacInStubTask(options: KaptOptions, logger: KaptLogger): Boolean? {
        val result = check(options)
        for ([processor, reference] in result.flagged) {
            logger.info { "Classfile annotation processing: falling back to stubs and javac: $processor references $reference" }
        }
        logger.info {
            "Classfile annotation processing: javac check took ${result.millis} ms " +
                    "(${result.processors} processors, ${result.classes} classes)"
        }
        val needsJavac = result.flagged.isNotEmpty()
        val stubsDir = options.stubsOutputDir
        if (stubsDir.isDirectory && stubsDir.walkTopDown().any { it.isFile } && hasJavaStubs(stubsDir) != needsJavac) {
            logger.error(
                "Classfile annotation processing: the processors' need for javac changed since the last build " +
                        "(now: ${if (needsJavac) "stubs and javac" else "classfiles"}); run a clean build"
            )
            return null
        }
        return needsJavac
    }

    /**
     * The kapt task's guard over classfiles: fails if a processor it loads needs javac, which the stub task did not see (processors found
     * on the compile classpath change without a non-incremental stub run).
     */
    fun checkInKaptTask(options: KaptOptions, logger: KaptLogger) {
        val result = check(options)
        logger.info { "Classfile annotation processing: javac guard took ${result.millis} ms" }
        val [processor, reference] = result.flagged.firstOrNull() ?: return
        val message = "Classfile annotation processing: $processor needs javac (it references $reference), " +
                "but the stub task wrote no Java stubs; run a clean build"
        logger.error(message)
        error(message)
    }

    private class Result(val flagged: List<Pair<String, String>>, val millis: Long, val processors: Int, val classes: Int)

    private fun check(options: KaptOptions): Result {
        val start = System.currentTimeMillis()
        val classpath = LinkedHashSet<File>(options.processingClasspath).apply {
            if (options[KaptFlag.INCLUDE_COMPILE_CLASSPATH]) addAll(options.compileClasspath)
        }.toList()
        val names = options.processors.ifEmpty { serviceNames(classpath) }
        val entries = LinkedHashMap<File, String?>()
        var classes = 0
        val flagged = ArrayList<Pair<String, String>>()
        URLClassLoader(classpath.map { it.toURI().toURL() }.toTypedArray(), null).use { loader ->
            for (name in names) {
                val path = name.replace('.', '/') + ".class"
                val entry = loader.getResource(path)?.let { entryOf(it.toURI(), path) } ?: continue
                val reference = entries.getOrPut(entry) {
                    val [count, found] = javacReference(entry)
                    classes += count
                    found
                }
                if (reference != null) flagged += name to reference
            }
        }
        return Result(flagged, System.currentTimeMillis() - start, names.size, classes)
    }

    /** Whether the stubs directory has Java stubs: the stubs mode fell back to current KAPT (it always writes `NonExistentClass.java`). */
    fun hasJavaStubs(stubsDir: File): Boolean =
        stubsDir.isDirectory && stubsDir.walkTopDown().any { it.isFile && it.name.endsWith(".java") }

    private fun serviceNames(classpath: List<File>): List<String> {
        val names = LinkedHashSet<String>()
        fun add(text: String) = text.lineSequence().map { it.substringBefore('#').trim() }.filterTo(names) { it.isNotEmpty() }
        for (file in classpath) {
            when {
                file.isDirectory -> file.resolve(SERVICE_FILE).takeIf { it.isFile }?.let { add(it.readText()) }
                file.isFile && file.extension.equals("jar", ignoreCase = true) -> ZipFile(file).use { zip ->
                    zip.getEntry(SERVICE_FILE)?.let { add(zip.getInputStream(it).bufferedReader().readText()) }
                }
            }
        }
        return names.toList()
    }

    /** The jar or the directory of a class resource. */
    private fun entryOf(uri: URI, path: String): File? = when (uri.scheme) {
        "jar" -> File(URI(uri.rawSchemeSpecificPart.substringBefore("!/")))
        "file" -> File(uri).path.removeSuffix(path.replace('/', File.separatorChar)).let(::File)
        else -> null
    }

    /** The number of classes read and the first class that references javac's API, if any. */
    private fun javacReference(entry: File): Pair<Int, String?> {
        var count = 0
        fun check(bytes: ByteArray): Boolean {
            count++
            val text = String(bytes, Charsets.ISO_8859_1)
            return JAVAC_PACKAGES.any { text.contains(it) }
        }
        if (entry.isDirectory) {
            for (file in entry.walkTopDown()) {
                if (file.isFile && file.name.endsWith(".class") && check(file.readBytes())) {
                    return count to file.relativeTo(entry).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
                }
            }
        } else if (entry.isFile) {
            ZipFile(entry).use { zip ->
                for (zipEntry in zip.entries()) {
                    if (!zipEntry.name.endsWith(".class")) continue
                    if (check(zip.getInputStream(zipEntry).use { it.readBytes() })) {
                        return count to zipEntry.name.removeSuffix(".class").replace('/', '.')
                    }
                }
            }
        }
        return count to null
    }
}
