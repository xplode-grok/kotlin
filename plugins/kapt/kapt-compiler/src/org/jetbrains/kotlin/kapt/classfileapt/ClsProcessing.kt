/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import com.sun.source.tree.AnnotationTree
import com.sun.source.tree.ClassTree
import com.sun.source.tree.CompilationUnitTree
import com.sun.source.tree.MethodTree
import com.sun.source.tree.VariableTree
import com.sun.tools.javac.api.JavacTool
import org.jetbrains.kotlin.kapt.base.KaptOptions
import org.jetbrains.kotlin.kapt.base.incremental.IncrementalProcessor
import org.jetbrains.kotlin.kapt.base.util.KaptLogger
import org.jetbrains.kotlin.kapt.base.util.info
import java.io.*
import java.util.Locale
import javax.annotation.processing.*
import javax.lang.model.SourceVersion
import javax.lang.model.element.*
import javax.lang.model.util.Elements
import javax.lang.model.util.Types
import javax.tools.Diagnostic
import javax.tools.DiagnosticListener
import javax.tools.FileObject
import javax.tools.JavaFileManager
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.StandardLocation

/**
 * Runs annotation processors over a model of the stub task's classfiles and of the classfiles of the dependencies, without stubs and
 * without javac. Copied from FIR KAPT2's `AptRunner`. Java sources of the module and the sources generated in a round are not modeled:
 * later rounds have no root elements. Where javac would see them, the run fails: a processor looks up a generated type, or a generated
 * declaration has an annotation that a processor supports by name.
 */
internal class ClsRunner(
    private val options: KaptOptions,
    private val logger: KaptLogger,
    private val env: ClsEnv,
) {
    private val types = ClsTypes(env)
    private val elements = ClsElementUtils(env, types)
    private val aptMessager = ClsMessager(logger)
    private val aptFiler = ClsFiler(options)

    private val processingEnv =
        ClsProcessingEnvironment(options.processingOptions, aptMessager, aptFiler, elements, types, sourceVersion(options))

    /** Runs [processors] with [rootElements] as the first round's root elements. Returns `false` if a processor reported an error. */
    fun run(processors: List<Processor>, rootElements: List<Element>): Boolean {
        for (processor in processors) processor.init(processingEnv)
        val supported = processors.associateWith { processor -> processor.supportedAnnotationTypes.map { pattern(it) } }
        val called = LinkedHashSet<Processor>()

        var roots: Set<Element> = rootElements.toSet()
        var round = 1
        while (true) {
            val roundEnv = ClsRoundEnvironment(elements, roots, processingOver = false, isErrorRaised = { aptMessager.errorRaised })
            val present = roundEnv.index.keys
            val unclaimed = present.toMutableSet()
            for (processor in processors) {
                val patterns = supported.getValue(processor)
                val matched = unclaimed.filterTo(LinkedHashSet()) { annotation -> patterns.any { it(annotation.qualifiedName.toString()) } }
                val takesAll = patterns.any { it("*") }
                if (processor !in called && matched.isEmpty() && !takesAll) continue
                called += processor
                if (processor.process(matched, roundEnv)) unclaimed -= matched
                reportMissedGeneratedTypes(processor)
            }
            if (aptMessager.errorRaised) return false
            val generated = aptFiler.takeGeneratedSources()
            logger.info { "Classfile annotation processing: round $round generated ${generated.size} sources" }
            if (generated.isEmpty()) break
            checkGeneratedSources(generated, processors)
            if (aptMessager.errorRaised) return false
            roots = emptySet()
            round++
            if (round > MAX_ROUNDS) break
        }

        val lastRound = ClsRoundEnvironment(elements, emptySet(), processingOver = true, isErrorRaised = { aptMessager.errorRaised })
        for (processor in called) {
            processor.process(emptySet(), lastRound)
            reportMissedGeneratedTypes(processor)
        }
        aptFiler.takeGeneratedSources()
        return !aptMessager.errorRaised
    }

    private fun reportMissedGeneratedTypes(processor: Processor) {
        for (name in elements.missedGeneratedTypes) {
            aptMessager.printMessage(
                Diagnostic.Kind.ERROR,
                "${processor.name} looked up $name, generated in an earlier round, which annotation processing over classfiles does not " +
                        "see. Set kapt.classfile.apt=false for this module."
            )
        }
        elements.missedGeneratedTypes.clear()
    }

    /**
     * Adds the types declared in the generated [sources] to [ClsElementUtils.generatedTypes] and reports those with a declaration annotated
     * with an annotation that one of [processors] supports by name (not `*`): javac would process them in the next round.
     */
    private fun checkGeneratedSources(sources: List<File>, processors: List<Processor>) {
        val annotated = LinkedHashSet<Triple<CompilationUnitTree, String, String>>()
        val javac = JavacTool.create()
        javac.getStandardFileManager(null, null, Charsets.UTF_8).use { fileManager ->
            val files = fileManager.getJavaFileObjectsFromFiles(sources)
            for (unit in javac.getTask(null, fileManager, DiagnosticListener<JavaFileObject> {}, null, null, files).parse()) {
                val pkg = unit.packageName?.toString()
                if (pkg != null) unit.packageAnnotations.mapTo(annotated) { Triple(unit, pkg, it.annotationType.toString()) }
                for (type in unit.typeDecls) {
                    if (type !is ClassTree) continue
                    forEachType(type, listOfNotNull(pkg, type.simpleName).joinToString(".")) { name, annotations ->
                        elements.generatedTypes += name
                        annotations.mapTo(annotated) { Triple(unit, name, it.annotationType.toString()) }
                    }
                }
            }
        }
        val exists = { name: String -> name in elements.generatedTypes || env.typeElementByCanonicalName(name) != null }
        for ([unit, element, annotation] in annotated) {
            val name = resolveTypeName(unit, annotation, exists) ?: continue
            val processor = processors.firstOrNull { processor ->
                processor.supportedAnnotationTypes.any { it != "*" && pattern(it)(name) }
            } ?: continue
            aptMessager.printMessage(
                Diagnostic.Kind.ERROR,
                "$element, generated in this run, has a declaration annotated with @$name, which ${processor.name} supports: javac " +
                        "would process it in the next round, annotation processing over classfiles cannot. Set kapt.classfile.apt=false " +
                        "for this module."
            )
        }
    }

    private fun pattern(supported: String): (String) -> Boolean = when {
        supported == "*" -> { _ -> true }
        supported.endsWith(".*") -> {
            val prefix = supported.removeSuffix("*")
            ({ name -> name.startsWith(prefix) })
        }
        else -> { name -> name == supported }
    }

    private companion object {
        const val MAX_ROUNDS = 100
    }
}

/** javac's `-source` (or `--release`) if the javac options give it, else the latest version. */
private fun sourceVersion(options: KaptOptions): SourceVersion {
    val value = options.javacOptions["-source"] ?: options.javacOptions["--source"] ?: options.javacOptions["--release"]
        ?: options.javacOptions["-release"] ?: return SourceVersion.latestSupported()
    val number = value.removePrefix("1.").toIntOrNull() ?: return SourceVersion.latestSupported()
    return SourceVersion.values().firstOrNull { it.name == "RELEASE_$number" } ?: SourceVersion.latestSupported()
}

private val Processor.name: String
    get() = (this as? IncrementalProcessor)?.processorName ?: javaClass.name

/** Calls [action] for [type] and each of its member types with the annotations that javac's rounds see on the type and its members. */
private fun forEachType(type: ClassTree, name: String, action: (String, List<AnnotationTree>) -> Unit) {
    val annotations = ArrayList<AnnotationTree>(type.modifiers.annotations)
    type.typeParameters.flatMapTo(annotations) { it.annotations }
    for (member in type.members) {
        when (member) {
            is ClassTree -> forEachType(member, "$name.${member.simpleName}", action)
            is MethodTree -> {
                annotations += member.modifiers.annotations
                member.typeParameters.flatMapTo(annotations) { it.annotations }
                member.parameters.flatMapTo(annotations) { it.modifiers.annotations }
            }
            is VariableTree -> annotations += member.modifiers.annotations
        }
    }
    action(name, annotations)
}

/**
 * The canonical name of the type [name] in [unit], as javac resolves it: the first segment through a single-type import, the package, or
 * an on-demand import. A qualified name whose first segment is no type is used as is; null if a simple name is not found.
 */
private fun resolveTypeName(unit: CompilationUnitTree, name: String, exists: (String) -> Boolean): String? {
    val first = name.substringBefore('.')
    val imports = unit.imports.filter { !it.isStatic }.map { it.qualifiedIdentifier.toString() }
    val resolved = imports.firstOrNull { it.endsWith(".$first") }
        ?: listOfNotNull(unit.packageName?.toString(), first).joinToString(".").takeIf(exists)
        ?: (imports.filter { it.endsWith(".*") } + "java.lang.*").map { it.dropLast(1) + first }.firstOrNull(exists)
        ?: return name.takeIf { '.' in it }
    return resolved + name.removePrefix(first)
}

/** A named class: processors print the class of their environment, MapStruct as the compiler that generated the code. */
internal class ClsProcessingEnvironment(
    private val options: Map<String, String>,
    private val messager: Messager,
    private val filer: Filer,
    private val elements: Elements,
    private val types: Types,
    private val sourceVersion: SourceVersion,
) : ProcessingEnvironment {
    override fun getOptions(): Map<String, String> = options
    override fun getMessager(): Messager = messager
    override fun getFiler(): Filer = filer
    override fun getElementUtils(): Elements = elements
    override fun getTypeUtils(): Types = types
    override fun getSourceVersion(): SourceVersion = sourceVersion
    override fun getLocale(): Locale = Locale.getDefault()
}

internal class ClsRoundEnvironment(
    private val elements: ClsElementUtils,
    private val roots: Set<Element>,
    private val processingOver: Boolean,
    private val isErrorRaised: () -> Boolean,
) : RoundEnvironment {
    /** Annotation type to the root elements, and the elements inside them, that it annotates. */
    val index: Map<TypeElement, Set<Element>> by lazy {
        val result = LinkedHashMap<TypeElement, MutableSet<Element>>()
        fun add(element: Element) {
            for (mirror in element.annotationMirrors) {
                val type = mirror.annotationType.asElement() as TypeElement
                result.getOrPut(type) { LinkedHashSet() } += element
            }
        }
        fun scan(element: Element) {
            add(element)
            when (element) {
                is TypeElement -> {
                    element.typeParameters.forEach(::add)
                    element.enclosedElements.forEach(::scan)
                }
                is ExecutableElement -> {
                    element.typeParameters.forEach(::add)
                    element.parameters.forEach(::add)
                }
            }
        }
        roots.forEach(::scan)
        addInherited(result)
        result
    }

    private fun addInherited(result: MutableMap<TypeElement, MutableSet<Element>>) {
        val inherited = result.keys.filter { annotation ->
            annotation.annotationMirrors.any {
                (it.annotationType.asElement() as TypeElement).qualifiedName.contentEquals("java.lang.annotation.Inherited")
            }
        }
        if (inherited.isEmpty()) return
        for (root in roots.filterIsInstance<TypeElement>()) {
            for (mirror in elements.getAllAnnotationMirrors(root)) {
                val type = mirror.annotationType.asElement() as TypeElement
                if (type in inherited) result.getOrPut(type) { LinkedHashSet() } += root
            }
        }
    }

    override fun processingOver(): Boolean = processingOver
    override fun errorRaised(): Boolean = isErrorRaised()
    override fun getRootElements(): Set<Element> = roots
    override fun getElementsAnnotatedWith(a: TypeElement): Set<Element> = index[a].orEmpty()

    override fun getElementsAnnotatedWith(a: Class<out Annotation>): Set<Element> {
        val type = elements.getTypeElement(a.canonicalName) ?: return emptySet()
        return getElementsAnnotatedWith(type)
    }
}

internal class ClsMessager(private val logger: KaptLogger) : Messager {
    var errorRaised = false
        private set

    override fun printMessage(kind: Diagnostic.Kind, msg: CharSequence): Unit = printMessage(kind, msg, null, null, null)
    override fun printMessage(kind: Diagnostic.Kind, msg: CharSequence, e: Element?): Unit = printMessage(kind, msg, e, null, null)
    override fun printMessage(kind: Diagnostic.Kind, msg: CharSequence, e: Element?, a: AnnotationMirror?): Unit =
        printMessage(kind, msg, e, a, null)

    override fun printMessage(kind: Diagnostic.Kind, msg: CharSequence, e: Element?, a: AnnotationMirror?, v: AnnotationValue?) {
        val text = if (e != null) "$e: $msg" else msg.toString()
        when (kind) {
            Diagnostic.Kind.ERROR -> {
                errorRaised = true
                logger.error(text)
            }
            Diagnostic.Kind.WARNING, Diagnostic.Kind.MANDATORY_WARNING -> logger.warn(text)
            else -> logger.info(text)
        }
    }
}

internal class ClsFiler(private val options: KaptOptions) : Filer {
    private val created = HashSet<String>()
    private val generatedSources = mutableListOf<File>()

    fun takeGeneratedSources(): List<File> = generatedSources.toList().also { generatedSources.clear() }

    override fun createSourceFile(name: CharSequence, vararg originatingElements: Element?): JavaFileObject =
        ClsFileObject(typeFile(options.sourcesOutputDir, name, ".java").also { generatedSources += it }, JavaFileObject.Kind.SOURCE)

    override fun createClassFile(name: CharSequence, vararg originatingElements: Element?): JavaFileObject =
        ClsFileObject(typeFile(options.classesOutputDir, name, ".class"), JavaFileObject.Kind.CLASS)

    private fun typeFile(root: File, name: CharSequence, extension: String): File =
        File(root, name.toString().substringAfter('/').replace('.', '/') + extension).also(::register)

    override fun createResource(
        location: JavaFileManager.Location, moduleAndPkg: CharSequence, relativeName: CharSequence, vararg originatingElements: Element?,
    ): FileObject {
        val file = resourceFile(location, moduleAndPkg, relativeName)
        register(file)
        return ClsFileObject(file, JavaFileObject.Kind.OTHER)
    }

    override fun getResource(location: JavaFileManager.Location, moduleAndPkg: CharSequence, relativeName: CharSequence): FileObject {
        val file = resourceFile(location, moduleAndPkg, relativeName)
        if (!file.isFile) throw FileNotFoundException(file.path)
        return ClsFileObject(file, JavaFileObject.Kind.OTHER)
    }

    private fun resourceFile(location: JavaFileManager.Location, moduleAndPkg: CharSequence, relativeName: CharSequence): File {
        val root = when (location) {
            StandardLocation.SOURCE_OUTPUT -> options.sourcesOutputDir
            StandardLocation.CLASS_OUTPUT -> options.classesOutputDir
            else -> options.getKotlinGeneratedSourcesDirectory()?.takeIf { location.name == "KOTLIN_GENERATED" }
                ?: throw IllegalArgumentException("Unsupported location: $location")
        }
        val pkg = moduleAndPkg.toString().substringAfter('/').replace('.', '/')
        return if (pkg.isEmpty()) File(root, relativeName.toString()) else File(File(root, pkg), relativeName.toString())
    }

    private fun register(file: File) {
        if (!created.add(file.canonicalPath)) throw FilerException("Attempt to reopen a file for path ${file.path}")
    }
}

private class ClsFileObject(private val file: File, kind: JavaFileObject.Kind) : SimpleJavaFileObject(file.toURI(), kind) {
    override fun getName(): String = file.path

    override fun openOutputStream(): OutputStream {
        file.parentFile.mkdirs()
        return BufferedOutputStream(FileOutputStream(file))
    }

    override fun openWriter(): Writer = OutputStreamWriter(openOutputStream(), Charsets.UTF_8)
    override fun openInputStream(): InputStream = BufferedInputStream(FileInputStream(file))
    override fun getCharContent(ignoreEncodingErrors: Boolean): CharSequence = file.readText()
    override fun getLastModified(): Long = file.lastModified()
    override fun delete(): Boolean = file.delete()
}
