/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import org.jetbrains.kotlin.kapt.base.KaptFlag
import org.jetbrains.kotlin.kapt.base.KaptOptions
import org.jetbrains.kotlin.kapt.base.incremental.DeclaredProcType
import org.jetbrains.kotlin.kapt.base.incremental.INCREMENTAL_ANNOTATION_MARKERS_FILE
import org.jetbrains.kotlin.kapt.base.incremental.IncrementalProcessor
import org.jetbrains.kotlin.kapt.base.incremental.parseIncrementalProcessorDeclarations
import org.jetbrains.kotlin.kapt.base.util.KaptLogger
import java.io.File
import java.lang.management.ManagementFactory
import java.net.URLClassLoader
import java.util.AbstractMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import javax.annotation.processing.Processor
import javax.management.ObjectName

/**
 * The processor names of the service files, and the incremental processors' declared types by name. Only JDK classes are cached: the
 * compiler loads this plugin in a new class loader for each compilation, so a class of the plugin would not cast in the next one.
 */
private typealias ClasspathScan = AbstractMap.SimpleImmutableEntry<List<String>, Map<String, String>>

/**
 * Loads the processors. With `kapt.classloaders.cache.size` above 0, from a class loader that is reused across builds in the same JVM,
 * like the kapt task's class loader cache, so that the processors' code stays warm. Copied from FIR KAPT2's `AptProcessorLoader`.
 *
 * The compiler loads this plugin in a new class loader for each compilation, and the Gradle daemon restores the system properties
 * after each build, so the cache is kept in the platform MBean server, which outlives both. A new processor class loader in each
 * build would also leak: `java.beans` keeps the classes it introspects (MapStruct's FreeMarker introspects its model classes)
 * behind soft references, and a class loader keeps the plugin's class loader through the access control context of its creation.
 */
internal object ClsProcessorLoader {
    /** The version names the shape of the cached entries, which a daemon may keep across plugin versions. */
    private val CACHE_NAME = ObjectName("org.jetbrains.kotlin.kapt:type=ClassfileAptProcessorClassLoaders,version=1")
    private const val SERVICE_FILE = "META-INF/services/javax.annotation.processing.Processor"

    @Suppress("UNCHECKED_CAST")
    private val cache: ConcurrentHashMap<String, AbstractMap.SimpleImmutableEntry<URLClassLoader, ClasspathScan>>
        get() {
            val server = ManagementFactory.getPlatformMBeanServer()
            synchronized(server) {
                if (!server.isRegistered(CACHE_NAME)) {
                    server.registerMBean(ClsProcessorClassLoaders(ConcurrentHashMap<String, Any>()), CACHE_NAME)
                }
            }
            return server.getAttribute(CACHE_NAME, "Cache") as ConcurrentHashMap<String, AbstractMap.SimpleImmutableEntry<URLClassLoader, ClasspathScan>>
        }

    /**
     * The processors, each wrapped as KAPT wraps it (`ProcessorLoaderImpl.wrapInIncrementalProcessor`): a processor that declares
     * itself incremental gets its processing environment wrapped, as under the kapt task.
     */
    fun load(options: KaptOptions, logger: KaptLogger): Loaded {
        val classpath = LinkedHashSet<File>(options.processingClasspath).apply {
            if (options[KaptFlag.INCLUDE_COMPILE_CLASSPATH]) addAll(options.compileClasspath)
        }.toList()
        fun newEntry() = AbstractMap.SimpleImmutableEntry(
            URLClassLoader(classpath.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getSystemClassLoader()),
            scanClasspath(classpath),
        )
        // Without a cache (`kapt.classloaders.cache.size` 0, as for the kapt task), each build gets a fresh class loader.
        val cacheSize = options.classfileAptCacheSize
        val entry = if (cacheSize <= 0) newEntry() else {
            val key = classpath.joinToString(File.pathSeparator) { "${it.absolutePath}@${it.lastModified()}" }
            val cache = cache
            cache.getOrPut(key) {
                if (cache.size >= cacheSize) cache.keys.firstOrNull()?.let { cache.remove(it)?.key?.close() }
                newEntry()
            }
        }
        val classLoader = entry.key
        val scan = entry.value
        val names = options.processors.ifEmpty { scan.key }
        val markers = scan.value
        val processors = names.mapNotNull { name ->
            try {
                Class.forName(name, true, classLoader).getDeclaredConstructor().newInstance() as Processor
            } catch (e: Throwable) {
                logger.warn("Can't load annotation processor $name: $e")
                null
            }
        }
        // Wrapped as the kapt task wraps them with incremental annotation processing on (the default).
        val allIncremental = processors.all { it.javaClass.name in markers }
        val wrapped = processors.map { processor ->
            val type = markers[processor.javaClass.name]
                ?.let { if (allIncremental) DeclaredProcType.valueOf(it) else DeclaredProcType.INCREMENTAL_BUT_OTHER_APS_ARE_NOT }
                ?: DeclaredProcType.NON_INCREMENTAL
            IncrementalProcessor(processor, type, logger)
        }
        return Loaded(wrapped, classLoader.takeIf { cacheSize <= 0 })
    }

    /** The processors, and the class loader to close after processing if it is not cached. */
    class Loaded(val processors: List<Processor>, private val ownClassLoader: URLClassLoader?) : java.io.Closeable {
        override fun close() {
            ownClassLoader?.close()
        }
    }

    private fun scanClasspath(classpath: List<File>): ClasspathScan {
        val names = LinkedHashSet<String>()
        val markers = HashMap<String, String>()
        fun add(text: String) = text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.forEach { names += it }
        for (file in classpath) {
            when {
                file.isDirectory -> {
                    file.resolve(SERVICE_FILE).takeIf { it.isFile }?.let { add(it.readText()) }
                    file.resolve(INCREMENTAL_ANNOTATION_MARKERS_FILE).takeIf { it.isFile }
                        ?.let { file -> parseIncrementalProcessorDeclarations(file.readLines()).forEach { markers[it.key] = it.value.name } }
                }
                file.isFile && file.extension.equals("jar", ignoreCase = true) -> ZipFile(file).use { zip ->
                    zip.getEntry(SERVICE_FILE)?.let { entry -> add(zip.getInputStream(entry).bufferedReader().readText()) }
                    zip.getEntry(INCREMENTAL_ANNOTATION_MARKERS_FILE)?.let { entry ->
                        parseIncrementalProcessorDeclarations(zip.getInputStream(entry).bufferedReader().readLines())
                            .forEach { markers[it.key] = it.value.name }
                    }
                }
            }
        }
        return ClasspathScan(names.toList(), markers)
    }
}

/** The MBean that holds the cache of [ClsProcessorLoader]. The class loader of the build that registered it stays loaded. */
internal interface ClsProcessorClassLoadersMBean {
    val cache: Any
}

internal class ClsProcessorClassLoaders(override val cache: Any) : ClsProcessorClassLoadersMBean
