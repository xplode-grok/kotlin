/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import org.jetbrains.kotlin.kapt.base.incremental.JavaClassCache
import org.jetbrains.kotlin.kapt.base.incremental.SourceFileStructure
import org.jetbrains.kotlin.kapt.base.incremental.SourcesStructureAnalysis
import java.io.File
import javax.lang.model.element.*
import javax.lang.model.type.*

/**
 * The key of a module class in KAPT's incremental cache: the path its stub would have (no file is written there). A top-level class and
 * the classes nested in it are one unit, as a stub is.
 */
internal fun ClsEnv.unitKey(topLevelInternalName: String): File =
    File(options.stubsOutputDir.absoluteFile.normalize(), "$topLevelInternalName.java")

/**
 * The classfile model's side of KAPT's incremental annotation processing (kapt-base's `incremental` package): the units of the changed
 * files, the root elements of an incremental run, and what javac's trees give the cache (`MentionedTypesTaskListener`): for a stub, read
 * from the model's elements of the class ([addSourceStructures]); for a generated source, from its compiled classes
 * ([addGeneratedStructures]).
 */
internal class ClsIncremental(private val env: ClsEnv, private val cache: JavaClassCache) : SourcesStructureAnalysis {
    private val options = env.options
    private val stubsDir = options.stubsOutputDir.absoluteFile.normalize()
    private val generated = ClsGeneratedStructures(options, cache)

    override var time: Long = 0
        private set
    override var failureReason: String? = null
        private set

    /** Gives each generated source its structure; returns false if one gets none ([ClsGeneratedStructures]). */
    fun addGeneratedStructures(): Boolean {
        val start = System.currentTimeMillis()
        return generated.addMissing().also { time += System.currentTimeMillis() - start }
    }

    fun deleteUntrustedClasses() = generated.deleteUntrustedClasses()

    fun writeGeneratedStructures() = generated.write()

    private fun internalNameOf(key: File): String? =
        key.absoluteFile.normalize().takeIf { it.extension == "java" && it.startsWith(stubsDir) }
            ?.relativeTo(stubsDir)?.invariantSeparatorsPath?.removeSuffix(".java")

    /**
     * The units of the changed files: a classfile of the stub task or an origin file, added, changed or removed, stands for its top-level
     * class. A removed class that was a unit stands for itself; a removed nested class is seen through its outer class's classfile,
     * whose InnerClasses changed; a class the model does not show has no unit. Java sources stay as they are.
     */
    fun changedUnits(changedFiles: List<File>): List<File> {
        val classesDir = options.incrementalDataOutputDir!!.absoluteFile.normalize()
        val result = LinkedHashSet<File>()
        for (changed in changedFiles) {
            val file = changed.absoluteFile.normalize()
            val dir = when {
                file.extension == "java" -> {
                    result += changed
                    continue
                }
                file.extension == "class" && file.startsWith(classesDir) -> classesDir
                file.extension == "kapt_origin" && file.startsWith(stubsDir) -> stubsDir
                else -> continue
            }
            val internalName = file.relativeTo(dir).invariantSeparatorsPath.substringBeforeLast('.')
            var element = env.typeElement(internalName)?.takeIf { it.isSource }
            while (element?.enclosingClass != null) element = element.enclosingClass
            when {
                element != null -> result += env.unitKey(element.node.name)
                cache.isAlreadyProcessed(env.unitKey(internalName).toURI()) -> result += env.unitKey(internalName)
            }
        }
        return result.toList()
    }

    /** The root elements of an incremental run: the shown top-level classes of [units], and NonExistentClass with them, as its stub. */
    fun rootsOf(units: Collection<File>): List<ClsTypeElement> {
        val names = units.mapNotNullTo(HashSet(), ::internalNameOf)
        val roots = env.sourceRoots.filter { it.node.name in names }
        return if (roots.isEmpty()) roots else env.sourceRoots.filter { it.node.name in names || it.node.name == ClsEnv.NON_EXISTENT_CLASS }
    }

    /** Records the structure of each root not in the cache, as javac's trees of its stub give it. */
    fun addSourceStructures(roots: List<ClsTypeElement>) {
        val start = System.currentTimeMillis()
        for (root in roots) {
            if (failureReason != null) break
            val key = env.unitKey(root.node.name)
            if (cache.isAlreadyProcessed(key.toURI())) continue
            try {
                cache.addSourceStructure(SourceFileStructure(key.toURI()).also { StructureOfElements(it).visitClass(root) })
            } catch (_: Throwable) {
                failureReason = "Running non-incrementally because analyzing ${key.toURI()} failed."
            }
        }
        time += System.currentTimeMillis() - start
    }
}

/**
 * javacVisitors.kt's `TypeTreeVisitor` and `ConstantTreeVisitor` over the model: a type records its class and its type arguments, not its
 * enclosing type; a member's own `private` makes its types private ones; annotation arguments give constants only, annotation defaults
 * give types and constants; bodies and field initializers give nothing (the stubs' initializers are literals).
 */
private class StructureOfElements(private val structure: SourceFileStructure) {
    fun visitClass(element: TypeElement) {
        val name = element.qualifiedName.toString()
        structure.addDeclaredType(name)
        structure.addMentionedType(name)
        annotations(element.annotationMirrors, abi = true)
        typeParameters(element.typeParameters, abi = true)
        type(element.superclass, abi = true)
        element.interfaces.forEach { type(it, abi = true) }
        for (member in element.enclosedElements) {
            when (member) {
                is TypeElement -> visitClass(member)
                is ExecutableElement -> {
                    val abi = Modifier.PRIVATE !in member.modifiers
                    annotations(member.annotationMirrors, abi)
                    type(member.returnType, abi)
                    for (parameter in member.parameters) {
                        type(parameter.asType(), abi)
                        annotations(parameter.annotationMirrors, abi)
                    }
                    member.defaultValue?.let { default ->
                        defaultTypes(default.value, abi)
                        constants(default.value)
                    }
                    member.thrownTypes.forEach { type(it, abi) }
                    typeParameters(member.typeParameters, abi)
                }
                is VariableElement -> {
                    val abi = member.kind != ElementKind.FIELD || Modifier.PRIVATE !in member.modifiers
                    type(member.asType(), abi)
                    annotations(member.annotationMirrors, abi)
                }
            }
        }
    }

    private fun typeParameters(parameters: List<TypeParameterElement>, abi: Boolean) {
        for (parameter in parameters) {
            annotations(parameter.annotationMirrors, abi)
            parameter.bounds.forEach { type(it, abi) }
        }
    }

    private fun mention(name: String, abi: Boolean) {
        if (abi) structure.addMentionedType(name) else structure.addPrivateType(name)
    }

    private fun type(type: TypeMirror, abi: Boolean) {
        when (type) {
            is ClsErrorType -> mention(type.name, abi)
            is DeclaredType -> {
                mention((type.asElement() as TypeElement).qualifiedName.toString(), abi)
                type.typeArguments.forEach { type(it, abi) }
            }
            is ArrayType -> type(type.componentType, abi)
            is WildcardType -> {
                type.extendsBound?.let { type(it, abi) }
                type.superBound?.let { type(it, abi) }
            }
        }
    }

    private fun annotations(mirrors: List<AnnotationMirror>, abi: Boolean) {
        for (mirror in mirrors) {
            val name = (mirror.annotationType.asElement() as TypeElement).qualifiedName.toString()
            structure.addMentionedAnnotations(name)
            mention(name, abi)
            mirror.elementValues.values.forEach { constants(it.value) }
        }
    }

    /** What `TypeTreeVisitor` records of an annotation default: the class of a class literal, the enum of a constant, annotations. */
    private fun defaultTypes(value: Any, abi: Boolean) {
        when (value) {
            is TypeMirror -> type(value, abi)
            is VariableElement -> mention((value.enclosingElement as TypeElement).qualifiedName.toString(), abi)
            is AnnotationMirror -> annotations(listOf(value), abi)
            is List<*> -> value.forEach { defaultTypes((it as AnnotationValue).value, abi) }
        }
    }

    /** `ConstantTreeVisitor`: each name an annotation value selects, by the class (or package) that owns it. */
    private fun constants(value: Any) {
        when (value) {
            is TypeMirror -> structure.addMentionedConstant(classLiteralOwner(value), "class")
            is VariableElement -> structure.addMentionedConstant(qualifiedName(value.enclosingElement), value.simpleName.toString())
            is AnnotationMirror -> {
                val type = value.annotationType.asElement()
                structure.addMentionedConstant(qualifiedName(type.enclosingElement), type.simpleName.toString())
                value.elementValues.values.forEach { constants(it.value) }
            }
            is List<*> -> value.forEach { constants((it as AnnotationValue).value) }
        }
    }

    /** javac's owner of `X.class`: the class, the primitive type, or its `Array` class for an array. */
    private fun classLiteralOwner(type: TypeMirror): String = when (type) {
        is ClsErrorType -> type.name
        is DeclaredType -> (type.asElement() as TypeElement).qualifiedName.toString()
        is ArrayType -> "Array"
        else -> type.toString()
    }

    private fun qualifiedName(element: Element): String = when (element) {
        is TypeElement -> element.qualifiedName.toString()
        is PackageElement -> element.qualifiedName.toString()
        else -> element.simpleName.toString()
    }
}
