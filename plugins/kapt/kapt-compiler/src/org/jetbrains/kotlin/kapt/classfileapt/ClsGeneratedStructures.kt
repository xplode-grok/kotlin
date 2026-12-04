/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import org.jetbrains.kotlin.kapt.base.KaptOptions
import org.jetbrains.kotlin.kapt.base.incremental.JavaClassCache
import org.jetbrains.kotlin.kapt.base.incremental.SourceFileStructure
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.AnnotationNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The structures of the generated sources in KAPT's cache, which current KAPT records from javac's trees; the model does not parse them.
 * Before an incremental run, each generated source gets one from the classes compileJava compiled from it, trusted only if all are newer
 * than the source; else [addMissing] returns false and the run is a full rebuild. compileJava does not recompile a source KAPT rewrote
 * unchanged, so [restoreMtimes] gives such a source its old mtime back. Not covered: KAPT's outputs loaded from the build cache while
 * compileJava stays up to date.
 */
internal class ClsGeneratedStructures(private val options: KaptOptions, private val cache: JavaClassCache) {
    /** Package directories of compileJava's output: the classes in them by `SourceFile`. */
    private val compiledBySource = HashMap<File, Map<String, List<Pair<File, ClassNode>>>>()

    /** The content hash and mtime of each generated source before the run. */
    private val before = HashMap<File, Pair<String, FileTime>>()

    /** [before] as the Gradle plugin records it ahead of its own wipes of the generated sources, in the same task execution. */
    private val pluginRecord = options.incrementalCache?.resolve("classfile-apt-generated-mtimes")

    fun addMissing(): Boolean {
        var complete = true
        forEachGenerated { source, internalName ->
            // A class that cannot be read counts as untrusted: a full rebuild.
            val structure = runCatching { readCompiled(source, internalName) }.getOrNull()
            if (structure != null) cache.addSourceStructure(structure) else complete = false
        }
        // The cache maps types to the sources that mention them when it is read; the structures added here count in this run.
        if (complete) cache.indexDependencies()
        return complete
    }

    /** Call before anything deletes or rewrites the generated sources. */
    fun recordMtimes() {
        val record = pluginRecord?.takeIf { it.isFile }
        if (record != null) {
            for (line in record.readLines()) {
                val [nanos, hash, path] = line.split(' ', limit = 3)
                before[File(options.sourcesOutputDir, path)] = hash to FileTime.from(nanos.toLong(), TimeUnit.NANOSECONDS)
            }
        } else {
            forEachGenerated { source, _ -> before[source] = hash(source) to Files.getLastModifiedTime(source.toPath()) }
        }
    }

    /** Gives each generated source rewritten with unchanged content its recorded mtime back. */
    fun restoreMtimes() {
        pluginRecord?.delete()
        for ([source, entry] in before) {
            val [hash, mtime] = entry
            val path = source.toPath()
            if (source.isFile && Files.getLastModifiedTime(path) != mtime && hash(source) == hash) Files.setLastModifiedTime(path, mtime)
        }
    }

    private inline fun forEachGenerated(action: (source: File, internalName: String) -> Unit) {
        val dir = options.sourcesOutputDir
        for (source in dir.walkTopDown()) {
            if (!source.isFile || source.extension != "java") continue
            val internalName = source.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".java")
            if (internalName.substringAfterLast('/') == "module-info") continue
            action(source, internalName)
        }
    }

    /** The structure javac's trees give, from the classes of [source] in compileJava's output; null unless they are all newer than it. */
    private fun readCompiled(source: File, internalName: String): SourceFileStructure? {
        val structure = SourceFileStructure(source.toURI())
        // javac's trees of a package-info declare and mention no type.
        if (internalName.substringAfterLast('/') == "package-info") return structure
        val root = options.compiledSources.firstOrNull { File(it, "$internalName.class").isFile } ?: return null
        val packageDir = File(root, internalName.substringBeforeLast('/', ""))
        val classes = compiledBySource.getOrPut(packageDir) { classesBySource(packageDir) }[source.name].orEmpty()
        val nodes = classes.associate { [_, node] -> node.name to node }
        if (internalName !in nodes || classes.any { [file, _] -> file.lastModified() <= source.lastModified() }) return null
        val reader = StructureOfClassfiles(structure, nodes)
        for (node in nodes.values) {
            if (node.innerClasses.none { it.name == node.name }) reader.visitClass(node, node.name.replace('/', '.'))
        }
        return structure
    }

    private fun classesBySource(packageDir: File): Map<String, List<Pair<File, ClassNode>>> =
        packageDir.listFiles { file -> file.isFile && file.extension == "class" }.orEmpty().map { file ->
            file to ClassNode().also { ClassReader(file.readBytes()).accept(it, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES) }
        }.filter { it.second.sourceFile != null }.groupBy { it.second.sourceFile }

    private fun hash(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}

/**
 * [StructureOfElements]' rules over the classes javac compiled from a source ([nodes], by internal name): a top-level class and its member
 * classes; no synthetic member (bridges, lambdas, accessors), no local or anonymous class. Names come from each classfile's InnerClasses.
 */
private class StructureOfClassfiles(private val structure: SourceFileStructure, private val nodes: Map<String, ClassNode>) {
    fun visitClass(node: ClassNode, qualified: String) {
        val inner = node.innerClasses.associateBy { it.name }
        fun nameOf(internal: String): String {
            val entry = inner[internal]
            return if (entry?.outerName != null && entry.innerName != null) nameOf(entry.outerName) + "." + entry.innerName
            else internal.replace('/', '.')
        }

        fun mention(name: String, abi: Boolean) {
            if (abi) structure.addMentionedType(name) else structure.addPrivateType(name)
        }

        fun type(sig: Sig, abi: Boolean) {
            when (sig) {
                is Sig.ClassRef -> {
                    val last = sig.segments.last()
                    mention(nameOf(last.internalName), abi)
                    for (argument in last.arguments) {
                        when (argument) {
                            is Argument.Exact -> type(argument.type, abi)
                            is Argument.Wildcard -> type(argument.bound, abi)
                            Argument.Star -> {}
                        }
                    }
                }
                is Sig.Array -> type(sig.component, abi)
                else -> {}
            }
        }

        fun typeOfDescriptor(descriptor: String, abi: Boolean) = type(SignatureReader.descriptorType(descriptor), abi)

        fun constants(value: Any?) {
            when (value) {
                is Type -> {
                    val owner = when (value.sort) {
                        Type.OBJECT -> nameOf(value.internalName)
                        Type.ARRAY -> "Array"
                        else -> value.className
                    }
                    structure.addMentionedConstant(owner, "class")
                }
                is Array<*> -> structure.addMentionedConstant(nameOf(Type.getType(value[0] as String).internalName), value[1] as String)
                is AnnotationNode -> {
                    val name = nameOf(Type.getType(value.desc).internalName)
                    structure.addMentionedConstant(name.substringBeforeLast('.', ""), name.substringAfterLast('.'))
                    value.values?.chunked(2)?.forEach { constants(it[1]) }
                }
                is List<*> -> value.forEach(::constants)
            }
        }

        fun annotations(abi: Boolean, vararg lists: List<AnnotationNode>?) {
            for (annotation in lists.flatMap { it.orEmpty() }) {
                val name = nameOf(Type.getType(annotation.desc).internalName)
                structure.addMentionedAnnotations(name)
                mention(name, abi)
                annotation.values?.chunked(2)?.forEach { constants(it[1]) }
            }
        }

        fun defaultTypes(value: Any?, abi: Boolean) {
            when (value) {
                is Type -> typeOfDescriptor(value.descriptor, abi)
                is Array<*> -> typeOfDescriptor(value[0] as String, abi)
                is AnnotationNode -> annotations(abi, listOf(value))
                is List<*> -> value.forEach { defaultTypes(it, abi) }
            }
        }

        structure.addDeclaredType(qualified)
        structure.addMentionedType(qualified)
        annotations(true, node.visibleAnnotations, node.invisibleAnnotations, node.visibleTypeAnnotations, node.invisibleTypeAnnotations)
        val classSignature = node.signature?.let { SignatureReader(it).classSignature() }
        if (classSignature != null) {
            classSignature.typeParameters.forEach { parameter -> parameter.bounds.forEach { type(it, true) } }
            classSignature.superclass?.let { type(it, true) }
            classSignature.interfaces.forEach { type(it, true) }
        } else {
            node.superName?.let { typeOfDescriptor("L$it;", true) }
            node.interfaces.forEach { typeOfDescriptor("L$it;", true) }
        }
        for (field in node.fields) {
            if (field.access and Opcodes.ACC_SYNTHETIC != 0) continue
            val abi = field.access and Opcodes.ACC_ENUM != 0 || field.access and Opcodes.ACC_PRIVATE == 0
            typeOfDescriptor(field.signature ?: field.desc, abi)
            annotations(
                abi, field.visibleAnnotations, field.invisibleAnnotations, field.visibleTypeAnnotations, field.invisibleTypeAnnotations,
            )
        }
        for (method in node.methods) {
            if (method.access and Opcodes.ACC_SYNTHETIC != 0 || method.name == "<clinit>") continue
            val abi = method.access and Opcodes.ACC_PRIVATE == 0
            val signature = method.signature?.let { SignatureReader(it).methodSignature() }
            if (signature != null) {
                signature.typeParameters.forEach { parameter -> parameter.bounds.forEach { type(it, abi) } }
                signature.parameters.forEach { type(it, abi) }
                type(signature.returnType, abi)
                signature.exceptions.forEach { type(it, abi) }
            } else {
                Type.getArgumentTypes(method.desc).forEach { typeOfDescriptor(it.descriptor, abi) }
                typeOfDescriptor(Type.getReturnType(method.desc).descriptor, abi)
            }
            if (signature?.exceptions.isNullOrEmpty()) method.exceptions.forEach { typeOfDescriptor("L$it;", abi) }
            annotations(
                abi, method.visibleAnnotations, method.invisibleAnnotations, method.visibleTypeAnnotations, method.invisibleTypeAnnotations,
            )
            method.visibleParameterAnnotations?.forEach { annotations(abi, it) }
            method.invisibleParameterAnnotations?.forEach { annotations(abi, it) }
            method.annotationDefault?.let { default ->
                defaultTypes(default, abi)
                constants(default)
            }
        }
        for (entry in node.innerClasses) {
            if (entry.outerName != node.name || entry.innerName == null || entry.access and Opcodes.ACC_SYNTHETIC != 0) continue
            nodes[entry.name]?.let { visitClass(it, qualified + "." + entry.innerName) }
        }
    }
}
