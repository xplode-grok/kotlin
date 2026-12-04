/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import org.jetbrains.kotlin.kapt.base.KaptFlag
import org.jetbrains.kotlin.kapt.base.KaptOptions
import org.jetbrains.kotlin.kapt.base.ProcessorLoaderImpl
import org.jetbrains.kotlin.kapt.base.computeSourcesToReprocess
import org.jetbrains.kotlin.kapt.base.finishIncrementalProcessing
import org.jetbrains.kotlin.kapt.base.incremental.IncrementalProcessor
import org.jetbrains.kotlin.kapt.base.incremental.JavaClassCacheManager
import org.jetbrains.kotlin.kapt.base.incremental.SourcesToReprocess
import org.jetbrains.kotlin.kapt.base.logString
import org.jetbrains.kotlin.kapt.base.util.KaptBaseError
import org.jetbrains.kotlin.kapt.base.util.KaptLogger
import org.jetbrains.kotlin.kapt.base.util.WriterBackedKaptLogger
import org.jetbrains.kotlin.kapt.base.util.doOpenInternalPackagesIfRequired
import org.jetbrains.kotlin.kapt.base.util.findClassLoaderWithJavac
import org.jetbrains.kotlin.kapt.base.util.info
import org.jetbrains.kotlin.kapt.base.util.runMemoryLeakDetection
import java.io.File

/**
 * Annotation processing over the stub task's classfiles and origin files, without javac. [kapt] is the kapt task's entry, called by the
 * Gradle worker instead of `org.jetbrains.kotlin.kapt.base.Kapt.kapt` when the classfile flag is set; it loads the processors as that
 * entry does. The compiler's apt mode calls [process].
 */
object ClsKapt {
    @JvmStatic
    @Suppress("unused")
    fun kapt(options: KaptOptions): Boolean {
        // As `Kapt.kapt`: the processors' parent class loader is javac's, and processors run in a JVM with javac's packages opened.
        doOpenInternalPackagesIfRequired()
        val logger = WriterBackedKaptLogger(options[KaptFlag.VERBOSE])
        logger.info { options.logString("annotation processing over classfiles") }

        ClsJavacCheck.checkInKaptTask(options, logger)

        ProcessorLoaderImpl(options, logger).use { processorLoader ->
            val processors = processorLoader.loadProcessors(findClassLoaderWithJavac())
            process(options, logger, processors.processors, jdkHome = null)
            runMemoryLeakDetection(options, processors, logger)
        }
        return true
    }

    /**
     * Runs [processors] over the model of the classfiles in [KaptOptions.incrementalDataOutputDir], the origin files in
     * [KaptOptions.stubsOutputDir], the compile classpath and the JDK of [jdkHome] (the running JVM's if null). Throws [KaptBaseError] as
     * javac's processing does: [KaptBaseError.Kind.ERROR_RAISED] if a processor reported an error, [KaptBaseError.Kind.EXCEPTION] if one
     * threw.
     */
    fun process(options: KaptOptions, logger: KaptLogger, processors: List<IncrementalProcessor>, jdkHome: File?) {
        if (processors.isEmpty()) return
        val start = System.currentTimeMillis()
        val succeeded = ClsEnv(options, jdkHome).use { env ->
            val cacheManager = options.incrementalCache?.let { JavaClassCacheManager(it, logger) }
            val incremental = cacheManager?.let { ClsIncremental(env, it.javaCache) }
            try {
                processWithCache(env, logger, processors, cacheManager, incremental).also { if (it) incremental?.deleteUntrustedClasses() }
            } finally {
                incremental?.writeGeneratedStructures()
                cacheManager?.close()
            }
        }
        logger.info { "Classfile annotation processing took ${System.currentTimeMillis() - start} ms" }
        if (!succeeded) throw KaptBaseError(KaptBaseError.Kind.ERROR_RAISED)
    }

    /**
     * KAPT's incremental annotation processing as `KaptContext` and `doAnnotationProcessing` run it over stubs: the classfiles and origin
     * files changed stand for their classes' stubs, and an incremental run's root elements are the classes to reprocess.
     */
    private fun processWithCache(
        env: ClsEnv,
        logger: KaptLogger,
        processors: List<IncrementalProcessor>,
        cacheManager: JavaClassCacheManager?,
        incremental: ClsIncremental?,
    ): Boolean {
        val options = env.options
        val changedFiles = incremental?.changedUnits(options.changedFiles) ?: options.changedFiles
        // Current KAPT's javac records the generated sources' structures as it enters them; here they come before the next run.
        val cacheIsComplete = incremental == null || !options[KaptFlag.INCREMENTAL_APT] || incremental.addGeneratedStructures()
        val sourcesToReprocess = computeSourcesToReprocess(options, cacheManager, logger, changedFiles, cacheIsComplete)
        // A full rebuild records every structure again: current KAPT keeps the old ones, so a stub that changed keeps its old edges.
        if (sourcesToReprocess is SourcesToReprocess.FullRebuild) cacheManager?.javaCache?.invalidateAll()
        // Current KAPT also reprocesses some types by name (`unchangedAggregatedTypes`): classes the processors generated. The model does
        // not show them, so no processor records one as its origin, and the list stays empty.
        val roots = when (sourcesToReprocess) {
            is SourcesToReprocess.FullRebuild -> env.sourceRoots
            is SourcesToReprocess.Incremental -> incremental!!.rootsOf(sourcesToReprocess.toReprocess)
        }

        // As `doAnnotationProcessing`, with the paths of the stubs the processed classes stand for.
        if (roots.isEmpty()) {
            if (logger.isVerbose) {
                logger.info("Skipping annotation processing as all sources are up-to-date.")
            }
            return true
        }
        if (logger.isVerbose) {
            logger.info("Processing java sources with annotation processors: ${roots.joinToString { env.unitKey(it.node.name).path }}")
            logger.info("Processing types with annotation processors: ")
        }

        // As javac's listener at ENTER, before the processors run.
        val analysis = incremental?.takeIf { processors.none { it.isUnableToRunIncrementally() } }?.apply { addSourceStructures(roots) }
        val succeeded = try {
            ClsRunner(options, logger, env).run(processors, roots)
        } catch (e: Throwable) {
            throw KaptBaseError(KaptBaseError.Kind.EXCEPTION, e)
        }
        finishIncrementalProcessing(cacheManager, processors, analysis, logger)
        return succeeded
    }
}
