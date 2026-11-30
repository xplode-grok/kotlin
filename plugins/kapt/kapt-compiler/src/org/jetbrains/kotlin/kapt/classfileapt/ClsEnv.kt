/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import kotlinx.kapt.KaptIgnored
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.isInterface
import org.jetbrains.kotlin.kapt.KaptContextForStubGeneration
import org.jetbrains.kotlin.kapt.base.KaptFlag
import org.jetbrains.kotlin.kapt.stubs.KaptLineMappingCollector
import org.jetbrains.kotlin.kapt.stubs.MemberData
import org.jetbrains.kotlin.kapt.stubs.MembersPositionComparator
import org.jetbrains.kotlin.kapt.stubs.getParametersInfo
import org.jetbrains.kotlin.kapt.util.isDefaultInterfaceMethod
import org.jetbrains.kotlin.load.java.JvmAbi
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.*
import java.io.Closeable
import java.io.File
import java.net.URI
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.zip.ZipFile
import javax.lang.model.element.Element
import javax.lang.model.element.ElementKind
import javax.lang.model.element.TypeElement
import javax.lang.model.type.TypeKind
import javax.lang.model.type.TypeMirror

/**
 * The classes of the model and how javac would show them. Module classes are the class nodes of the stub task's codegen
 * ([KaptContextForStubGeneration.compiledClasses]), shown as javac shows their stubs: the stub converter's rules, with what class nodes
 * lack taken from the converter's sources (origins, FIR). Classes of an incremental run that were not recompiled are the classfiles in
 * the incremental data directory, shown by the same rules without origins. Library and JDK classes are read from the classpath and the
 * JDK image, shown as javac's `ClassReader` shows them.
 */
internal class ClsEnv(val kaptContext: KaptContextForStubGeneration) : Closeable {
    val options = kaptContext.options
    private val stripMetadata = options[KaptFlag.STRIP_METADATA]

    private val moduleNodes: Map<String, ClassNode> = LinkedHashMap<String, ClassNode>().apply {
        for (node in kaptContext.compiledClasses) put(node.name, node)
    }

    private val nonExistentClass: ClassNode = ClassNode().apply {
        version = Opcodes.V1_8
        access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER
        name = NON_EXISTENT_CLASS
        superName = "java/lang/Object"
        // javac adds the default constructor of the stub `public final class NonExistentClass {}`.
        methods.add(MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null))
    }

    /** Classfiles of the module in the incremental data directory that this run did not compile. */
    private val cleanFiles: Map<String, File> = run {
        val dir = options.incrementalDataOutputDir ?: return@run emptyMap()
        if (!dir.isDirectory) return@run emptyMap()
        val result = LinkedHashMap<String, File>()
        dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { file ->
            val name = file.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".class")
            if (name !in moduleNodes && !name.startsWith("META-INF/")) result[name] = file
        }
        result
    }

    private val classpath = ClasspathIndex(options.compileClasspath)
    private val jdk: JdkImage? = JdkImage.open(kaptContext.configuration.get(JVMConfigurationKeys.JDK_HOME))

    private val typeElements = HashMap<String, ClsTypeElement?>()
    private val packages = HashMap<String, ClsPackageElement>()
    private val missingClasses = HashMap<String, ClsTypeElement>()
    private val rawTypes = HashMap<ClsTypeElement, ClsDeclaredType>()
    private val lineMappings = KaptLineMappingCollector(kaptContext)
    private val registeredForPositions = HashSet<String>()
    val firInitializers = ClsFirInitializers(kaptContext)

    /** The root elements of the first round: the module's top-level classes, as javac gets them from the stubs. */
    val sourceRoots: List<ClsTypeElement> by lazy {
        val names = moduleNodes.keys + cleanFiles.keys + NON_EXISTENT_CLASS
        names.mapNotNull { name -> typeElement(name)?.takeIf { it.isSource && it.innerEntry == null } }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Classes

    fun typeElement(internalName: String): ClsTypeElement? {
        if (internalName in typeElements) return typeElements[internalName]
        val element = loadTypeElement(internalName)
        typeElements[internalName] = element
        return element
    }

    private fun loadTypeElement(internalName: String): ClsTypeElement? {
        moduleNodes[internalName]?.let { node ->
            val irClass = kaptContext.origins[node]?.declaration as? IrClass ?: return null
            if (!isVisibleSourceClass(node)) return null
            return ClsTypeElement(this, node, isSource = true, irClass = irClass, bytes = null)
        }
        if (internalName == NON_EXISTENT_CLASS) return ClsTypeElement(this, nonExistentClass, isSource = true, irClass = null, bytes = null)
        cleanFiles[internalName]?.let { file ->
            val node = ClassNode()
            // With code: parameter names come from the local variable tables, as for the classes compiled in this run.
            ClassReader(file.readBytes()).accept(node, ClassReader.SKIP_FRAMES)
            if (!isVisibleSourceClass(node)) return null
            return ClsTypeElement(this, node, isSource = true, irClass = null, bytes = null)
        }
        val bytes = jdk?.read(internalName) ?: classpath.read(internalName) ?: return null
        val node = ClassNode()
        ClassReader(bytes).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        if (node.access and Opcodes.ACC_SYNTHETIC != 0) return null
        return ClsTypeElement(this, node, isSource = false, irClass = null, bytes = bytes)
    }

    /** The converter writes no stub for synthetic, local and anonymous classes, nor for the classes of enum entries. */
    private fun isVisibleSourceClass(node: ClassNode): Boolean {
        if (node.access and Opcodes.ACC_SYNTHETIC != 0) return false
        val entry = node.innerClasses.firstOrNull { it.name == node.name } ?: return true
        val outerName = entry.outerName ?: return false
        val outer = moduleNodes[outerName] ?: return true
        return !(outer.access and Opcodes.ACC_ENUM != 0 && node.superName == outerName && outer.fields.any { it.name == entry.innerName })
    }

    /** An element for a class that is not found, for the error types that name it. */
    private fun missingClass(internalName: String): ClsTypeElement = missingClasses.getOrPut(internalName) {
        val node = ClassNode().apply {
            access = Opcodes.ACC_PUBLIC
            name = internalName
            superName = "java/lang/Object"
        }
        ClsTypeElement(this, node, isSource = false, irClass = null, bytes = null)
    }

    /** A class by its canonical name, resolved as javac resolves a qualified name: the first prefix that is a class, then members. */
    fun typeElementByCanonicalName(name: String): ClsTypeElement? {
        val segments = name.split('.')
        for (k in segments.indices) {
            val top = (segments.subList(0, k) + segments[k]).joinToString("/")
            var element = typeElement(top) ?: continue
            for (member in segments.subList(k + 1, segments.size)) {
                element = typeElement(element.node.name + "$" + member)
                    ?.takeIf { it.enclosingClass === element } ?: return null
            }
            return element
        }
        return null
    }

    fun packageElement(name: String): ClsPackageElement = packages.getOrPut(name) { ClsPackageElement(this, name) }

    fun packageExists(name: String): Boolean {
        val path = name.replace('.', '/')
        return moduleNodes.keys.any { it.substringBeforeLast('/', "") == path } || classpath.hasPackage(path) ||
                jdk?.hasPackage(path) == true || cleanFiles.keys.any { it.substringBeforeLast('/', "") == path }
    }

    fun packageMembers(name: String): List<Element> {
        val path = name.replace('.', '/')
        val names = LinkedHashSet<String>()
        (moduleNodes.keys + cleanFiles.keys).filterTo(names) { it.substringBeforeLast('/', "") == path }
        jdk?.classesIn(path)?.let { names += it }
        names += classpath.classesIn(path)
        return names.mapNotNull { typeElement(it) }.filter { it.innerEntry == null }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Types

    fun objectType(): ClsDeclaredType = declaredTypeOf("java/lang/Object") ?: error("No java.lang.Object")

    fun declaredTypeOf(internalName: String): ClsDeclaredType? = typeElement(internalName)?.let { rawType(it) }

    fun rawType(element: ClsTypeElement): ClsDeclaredType = rawTypes.getOrPut(element) {
        val outer = element.enclosingClass?.takeIf { element.isInner }?.let { rawType(it) } ?: ClsNoType.NONE
        ClsDeclaredType(element, emptyList(), outer)
    }

    fun typeOfInternalName(internalName: String): TypeMirror =
        typeElement(internalName)?.let { rawType(it) } ?: errorType(internalName)

    private fun errorType(internalName: String): ClsErrorType =
        ClsErrorType(internalName.replace('/', '.').replace('$', '.'), missingClass(internalName))

    fun typeOfDescriptor(descriptor: String, scope: Element?): TypeMirror = typeOf(SignatureReader.descriptorType(descriptor), scope)

    fun typeOf(sig: Sig, scope: Element?): TypeMirror = when (sig) {
        is Sig.Primitive -> ClsPrimitiveType.ofDescriptor(sig.descriptor)
        is Sig.Array -> ClsArrayType(typeOf(sig.component, scope))
        is Sig.TypeVar -> typeVariable(sig.name, scope)?.asType() ?: ClsErrorType(sig.name, null)
        is Sig.ClassRef -> classType(sig, scope)
    }

    private fun typeVariable(name: String, scope: Element?): ClsTypeParameterElement? = when (scope) {
        is ClsExecutableElement -> scope.typeVariable(name)
        is ClsTypeElement -> scope.typeVariable(name)
        is ClsTypeParameterElement -> typeVariable(name, scope.genericElement)
        else -> null
    }

    private fun classType(sig: Sig.ClassRef, scope: Element?): TypeMirror {
        var result: ClsDeclaredType? = null
        for (segment in sig.segments) {
            val element = typeElement(segment.internalName) ?: return errorType(segment.internalName)
            val arguments = segment.arguments.map { argument ->
                when (argument) {
                    is Argument.Star -> ClsWildcardType(null, null)
                    is Argument.Wildcard -> {
                        val bound = typeOf(argument.bound, scope)
                        if (argument.isExtends) ClsWildcardType(bound, null) else ClsWildcardType(null, bound)
                    }
                    is Argument.Exact -> typeOf(argument.type, scope)
                }
            }
            val outer: TypeMirror = when {
                !element.isInner -> ClsNoType.NONE
                result != null -> result
                else -> element.enclosingClass?.let { rawType(it) } ?: ClsNoType.NONE
            }
            result = if (arguments.isEmpty() && outer === ClsNoType.NONE) rawType(element) else ClsDeclaredType(element, arguments, outer)
        }
        return result!!
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Flags

    fun classFlags(element: ClsTypeElement): Int {
        val node = element.node
        val nested = element.innerEntry?.outerName != null
        if (!element.isSource) {
            val access = element.innerEntry?.access ?: node.access
            var flags = access and CLASS_MASK
            if (node.access and Opcodes.ACC_INTERFACE != 0) flags = flags or Opcodes.ACC_ABSTRACT
            return flags
        }
        // The converter's flags (`getClassAccessFlags`, `convertModifiers`).
        var access = node.access
        val isEnum = node.access and Opcodes.ACC_ENUM != 0
        if (isEnum) access = access and Opcodes.ACC_FINAL.inv()
        val outer = element.enclosingClass
        val irClass = element.irClass
        val outerIsInterface = (irClass?.parent as? IrClass)?.isInterface ?: (outer != null && outer.node.access and Opcodes.ACC_INTERFACE != 0)
        if (nested && outerIsInterface) {
            access = (access or Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC) and Opcodes.ACC_PRIVATE.inv() and Opcodes.ACC_PROTECTED.inv()
        } else if (nested && !element.isInner) {
            access = access or Opcodes.ACC_STATIC
        }
        var flags = access and CLASS_MASK
        if (isEnum) flags = flags and Opcodes.ACC_ABSTRACT.inv()
        // javac's implicit flags of a source class.
        if (node.access and Opcodes.ACC_INTERFACE != 0) {
            flags = flags or Opcodes.ACC_ABSTRACT
            if (nested) flags = flags or Opcodes.ACC_STATIC
        }
        if (isEnum) {
            if (nested) flags = flags or Opcodes.ACC_STATIC
            val hasEntryBodies = node.innerClasses.any { inner ->
                inner.outerName == node.name && moduleNodes[inner.name]?.superName == node.name
            }
            if (!hasEntryBodies) flags = flags or Opcodes.ACC_FINAL
        }
        return flags
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Members

    fun members(element: ClsTypeElement): List<ClsElement> =
        if (element.isSource) sourceMembers(element) else libraryMembers(element)

    private fun libraryMembers(element: ClsTypeElement): List<ClsElement> {
        val node = element.node
        val result = ArrayList<ClsElement>()
        for (inner in node.innerClasses) {
            if (inner.outerName != node.name || inner.name == node.name) continue
            if (inner.access and Opcodes.ACC_SYNTHETIC != 0) continue
            typeElement(inner.name)?.let { result += it }
        }
        for (field in node.fields) {
            if (field.access and Opcodes.ACC_SYNTHETIC != 0) continue
            result += libraryField(element, field)
        }
        for (method in node.methods) {
            if (method.access and Opcodes.ACC_SYNTHETIC != 0 || method.name == "<clinit>") continue
            result += libraryMethod(element, method)
        }
        return result
    }

    private fun libraryField(owner: ClsTypeElement, field: FieldNode): ClsVariableElement {
        val isEnumConstant = field.access and Opcodes.ACC_ENUM != 0
        val constant = if (field.access and Opcodes.ACC_FINAL != 0) field.value?.let { coerceConstant(it, field.desc) } else null
        return ClsVariableElement(
            this, owner, field.name, if (isEnumConstant) ElementKind.ENUM_CONSTANT else ElementKind.FIELD, field.access and FIELD_MASK,
            rawAnnotations(field.visibleAnnotations, field.invisibleAnnotations),
            { typeOfDescriptor(field.signature ?: field.desc, owner) }, constant, field,
        )
    }

    private fun libraryMethod(owner: ClsTypeElement, method: MethodNode): ClsExecutableElement {
        var flags = method.access and METHOD_MASK
        if (owner.node.access and Opcodes.ACC_INTERFACE != 0 && method.access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_STATIC or Opcodes.ACC_PRIVATE) == 0) {
            flags = flags or ClsElement.DEFAULT_FLAG
        }
        val signature = method.signature?.let { SignatureReader(it).methodSignature() }
        val descriptorParameters = Type.getArgumentTypes(method.desc)
        // javac drops the outer instance of an inner class's constructor.
        val dropOuter = method.name == "<init>" && owner.isInner && signature == null
        return ClsExecutableElement(
            this, owner, method, flags, rawAnnotations(method.visibleAnnotations, method.invisibleAnnotations), signature,
            parametersProvider = { executable ->
                val types: List<TypeMirror> = signature?.parameters?.map { typeOf(it, executable) }
                    ?: descriptorParameters.drop(if (dropOuter) 1 else 0).map { typeOfDescriptor(it.descriptor, executable) }
                val offset = descriptorParameters.size - types.size
                val names = libraryParameterNames(owner, method, types.size, offset)
                types.mapIndexed { index, type ->
                    val annotations = rawAnnotations(
                        method.visibleParameterAnnotations?.getOrNull(index), method.invisibleParameterAnnotations?.getOrNull(index)
                    )
                    ClsParameterSpec(names[index], type, 0, annotations)
                }
            },
            isVarargs = method.access and Opcodes.ACC_VARARGS != 0, origin = null,
        )
    }

    /** javac's `ClassReader` with `saveParameterNames`: MethodParameters, then the local variable table, then `argN`. */
    private fun libraryParameterNames(owner: ClsTypeElement, method: MethodNode, count: Int, offset: Int): List<String> {
        method.parameters?.takeIf { it.size >= count }?.let { parameters ->
            val names = parameters.takeLast(count).map { it.name }
            if (names.all { it != null }) return names
        }
        val withCode = owner.localVariablesOf(method)
        val variables = withCode?.localVariables.orEmpty().filter { it.start == withCode!!.instructions.first || isFirstLabel(withCode, it) }
        val descriptorParameters = Type.getArgumentTypes(method.desc)
        var slot = if (method.access and Opcodes.ACC_STATIC != 0) 0 else 1
        val result = ArrayList<String>(count)
        val used = HashSet<String>()
        for ([index, type] in descriptorParameters.withIndex()) {
            if (index >= offset) {
                var name = variables.firstOrNull { it.index == slot }?.name
                if (name == null) {
                    var prefix = "arg"
                    while (true) {
                        name = prefix + used.size
                        if (name !in used) break
                        prefix += "$"
                    }
                }
                used += name
                result += name
            }
            slot += type.size
        }
        return result
    }

    private fun isFirstLabel(method: MethodNode, variable: LocalVariableNode): Boolean {
        var insn = method.instructions.first
        while (insn != null && insn !is LabelNode) insn = insn.next
        return insn === variable.start
    }

    private val methodsWithCode = IdentityHashMap<ClsTypeElement, Map<String, MethodNode>>()

    fun methodWithCode(owner: ClsTypeElement, bytes: ByteArray?, method: MethodNode): MethodNode? {
        if (bytes == null) return method
        val methods = methodsWithCode.getOrPut(owner) {
            val node = ClassNode()
            ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES)
            node.methods.associateBy { it.name + it.desc }
        }
        return methods[method.name + method.desc]
    }

    private fun sourceMembers(element: ClsTypeElement): List<ClsElement> {
        val node = element.node
        val isEnum = element.kind == ElementKind.ENUM
        val isAnnotation = node.access and Opcodes.ACC_ANNOTATION != 0
        val classPosition = position(node)

        val enumConstants = node.fields.filter { it.access and Opcodes.ACC_ENUM != 0 }.mapNotNull { sourceField(element, it) }

        val members = ArrayList<ClsElement>()
        val data = IdentityHashMap<ClsElement, MemberData>()
        for (field in node.fields) {
            if (field.access and Opcodes.ACC_ENUM != 0) continue
            val converted = sourceField(element, field) ?: continue
            members += converted
            data[converted] = MemberData(field.name, field.desc, position(node, field))
        }
        var implicitEnumMethods: List<ClsElement> = emptyList()
        for (method in node.methods) {
            if (isEnum && isImplicitEnumMethod(node, method)) continue
            if (isAnnotation && method.access and Opcodes.ACC_STATIC != 0) continue
            val converted = sourceMethod(element, method) ?: continue
            members += converted
            data[converted] = MemberData(method.name, method.desc, position(node, method))
        }
        if (isEnum) {
            implicitEnumMethods = node.methods.filter { isImplicitEnumMethod(node, it) }.map { implicitEnumMethod(element, it) }
        }
        for (inner in node.innerClasses) {
            if (inner.outerName != node.name || inner.name == node.name) continue
            val nested = typeElement(inner.name) ?: continue
            if (!nested.isSource) continue
            members += nested
            data[nested] = MemberData(inner.name, Type.getObjectType(inner.name).descriptor, position(nested.node))
        }
        val sorted = members.sortedWith(MembersPositionComparator(classPosition, data))
        // javac enters member classes first, then the implicit enum methods, then the stub's declarations in order.
        return sorted.filter { it is ClsTypeElement } + implicitEnumMethods + enumConstants + sorted.filter { it !is ClsTypeElement }
    }

    private fun isImplicitEnumMethod(node: ClassNode, method: MethodNode): Boolean =
        method.name == "values" && method.desc == "()[L${node.name};" ||
                method.name == "valueOf" && method.desc == "(Ljava/lang/String;)L${node.name};"

    private fun implicitEnumMethod(owner: ClsTypeElement, method: MethodNode): ClsExecutableElement =
        ClsExecutableElement(
            this, owner, method, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, emptyList(), null,
            parametersProvider = { executable ->
                Type.getArgumentTypes(method.desc).map { ClsParameterSpec("name", typeOfDescriptor(it.descriptor, executable), 0, emptyList()) }
            },
            isVarargs = false, origin = null,
        )

    private fun sourceField(owner: ClsTypeElement, field: FieldNode): ClsVariableElement? {
        if (field.access and Opcodes.ACC_SYNTHETIC != 0 || isIgnored(field.invisibleAnnotations)) return null
        val isEnumConstant = field.access and Opcodes.ACC_ENUM != 0
        var flags = field.access and FIELD_MASK
        if (owner.node.access and Opcodes.ACC_INTERFACE != 0 || isEnumConstant) {
            flags = flags or Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL
        }
        val origin = kaptContext.origins[field]?.declaration
        return ClsVariableElement(
            this, owner, field.name, if (isEnumConstant) ElementKind.ENUM_CONSTANT else ElementKind.FIELD, flags,
            sourceAnnotations(field.access, field.visibleAnnotations, field.invisibleAnnotations, override = false),
            { typeOfDescriptor(field.signature ?: field.desc, owner) },
            if (isEnumConstant) null else firInitializers.stubConstant(field, origin),
            field,
        )
    }

    private fun sourceMethod(owner: ClsTypeElement, method: MethodNode): ClsExecutableElement? {
        val node = owner.node
        if (isIgnored(method.invisibleAnnotations)) return null
        val declaration = kaptContext.origins[method]?.declaration as? IrFunction
        if (owner.irClass != null && declaration == null) return null
        if (owner.irClass == null && method.name == "<clinit>") return null
        val isAnnotationHolderForProperty = method.access and Opcodes.ACC_SYNTHETIC != 0 && method.access and Opcodes.ACC_STATIC != 0 &&
                method.name.endsWith(JvmAbi.ANNOTATED_PROPERTY_METHOD_NAME_SUFFIX)
        if (method.access and Opcodes.ACC_SYNTHETIC != 0 && !isAnnotationHolderForProperty) return null

        val isOverride = declaration is IrSimpleFunction && isJvmOverride(declaration)
        val isConstructor = method.name == "<init>"
        val isEnum = node.access and Opcodes.ACC_ENUM != 0
        val access = if (isEnum && isConstructor) method.access and VISIBILITY_MASK.inv() else method.access
        var flags = access and METHOD_MASK
        if (isDefaultInterfaceMethod(node, access)) flags = flags or ClsElement.DEFAULT_FLAG
        // javac's implicit flags.
        val isInterface = node.access and Opcodes.ACC_INTERFACE != 0
        if (isInterface && flags and Opcodes.ACC_PRIVATE == 0) flags = flags or Opcodes.ACC_PUBLIC
        if (isEnum && isConstructor) flags = flags or Opcodes.ACC_PRIVATE

        val signature = method.signature?.let { SignatureReader(it).methodSignature() }
        val infos = if (declaration != null) {
            method.getParametersInfo(node, owner.irClass?.isInner == true, declaration).map { Triple(it.name, it.type, it) }
        } else {
            cleanParametersInfo(owner, method)
        }
        val varargIndex = infos.lastIndex.takeIf { it >= 0 && method.access and Opcodes.ACC_VARARGS != 0 && infos[it].second.sort == Type.ARRAY }

        return ClsExecutableElement(
            this, owner, method, flags, sourceAnnotations(method.access, method.visibleAnnotations, method.invisibleAnnotations, isOverride),
            signature,
            parametersProvider = { executable ->
                val sigParameters = signature?.parameters?.takeIf { it.size >= infos.size }?.takeLast(infos.size)
                infos.mapIndexed { index, [rawName, rawType, info] ->
                    val name = when {
                        rawName == "_" -> "p$index"
                        isValidIdentifier(rawName) -> rawName
                        else -> "p" + index + "_" + rawName.hashCode().ushr(1)
                    }
                    val type = sigParameters?.get(index)?.let { typeOf(it, executable) } ?: typeOfDescriptor(rawType.descriptor, executable)
                    val visible = (info as? org.jetbrains.kotlin.kapt.stubs.ParameterInfo)?.visibleAnnotations
                        ?: method.visibleParameterAnnotations?.getOrNull(index)
                    val invisible = (info as? org.jetbrains.kotlin.kapt.stubs.ParameterInfo)?.invisibleAnnotations
                        ?: method.invisibleParameterAnnotations?.getOrNull(index)
                    ClsParameterSpec(name, type, 0, sourceAnnotations(0, visible, invisible, override = false))
                }
            },
            isVarargs = varargIndex != null, origin = declaration,
        )
    }

    /** [getParametersInfo] without an IR origin, for the classes of an incremental run that were not recompiled. */
    private fun cleanParametersInfo(owner: ClsTypeElement, method: MethodNode): List<Triple<String, Type, Any?>> {
        val isConstructor = method.name == "<init>"
        val start = when {
            isConstructor && owner.node.access and Opcodes.ACC_ENUM != 0 -> 2
            isConstructor && owner.isInner -> 1
            else -> 0
        }
        val types = Type.getArgumentTypes(method.desc)
        val isAbstract = method.access and Opcodes.ACC_ABSTRACT != 0
        val offset = if (method.access and Opcodes.ACC_STATIC != 0) 0 else 1
        return (start until types.size).map { index ->
            var name: String? = if (isAbstract && !isConstructor) method.parameters?.getOrNull(index - start)?.name else null
            name = name ?: method.localVariables?.getOrNull(index + offset)?.name
            if (name == null || name.startsWith("<") && name.endsWith(">")) name = "p${index - start}"
            Triple(name, types[index], null)
        }
    }

    private fun isJvmOverride(function: IrSimpleFunction): Boolean = when {
        function.overriddenSymbols.isEmpty() -> false
        function.annotations.none { it.type.classFqName?.asString() == "kotlin.jvm.JvmExposeBoxed" } -> true
        else -> function.overriddenSymbols.any { it.owner.name == function.name }
    }

    private fun isIgnored(annotations: List<AnnotationNode>?): Boolean =
        annotations?.any { Type.getType(it.desc).className == KaptIgnored::class.java.name } ?: false

    private fun isValidIdentifier(name: String): Boolean =
        name.isNotEmpty() && Character.isJavaIdentifierStart(name[0]) && name.all { Character.isJavaIdentifierPart(it) } &&
                name !in JAVA_KEYWORDS

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Annotations

    /** The converter's annotation rules (`convertModifiers`, `filterAndConvertAnnotation`). */
    fun sourceAnnotations(
        access: Int, visible: List<AnnotationNode>?, invisible: List<AnnotationNode>?, override: Boolean,
    ): List<ClsAnnotationMirror> {
        val result = ArrayList<ClsAnnotationMirror>()
        var seenOverride = false
        fun add(annotation: AnnotationNode) {
            if (annotation.desc == "Ljava/lang/Override;") {
                if (seenOverride) return
                seenOverride = true
            }
            val fqName = Type.getType(annotation.desc).className
            if (BLACKLISTED_ANNOTATIONS.any { fqName.startsWith(it) } || stripMetadata && fqName == "kotlin.Metadata") return
            result += annotationMirror(annotation)
        }
        visible?.forEach(::add)
        if (override) add(AnnotationNode("Ljava/lang/Override;"))
        invisible?.forEach(::add)
        if (access and Opcodes.ACC_DEPRECATED != 0) result += annotationMirror(AnnotationNode("Ljava/lang/Deprecated;"))
        return result
    }

    private fun rawAnnotations(visible: List<AnnotationNode>?, invisible: List<AnnotationNode>?): List<ClsAnnotationMirror> {
        if (visible.isNullOrEmpty() && invisible.isNullOrEmpty()) return emptyList()
        return (visible.orEmpty() + invisible.orEmpty()).map { annotationMirror(it) }
    }

    fun annotationsOf(
        element: ClsTypeElement, access: Int, visible: List<AnnotationNode>?, invisible: List<AnnotationNode>?, override: Boolean,
    ): List<ClsAnnotationMirror> =
        if (element.isSource) sourceAnnotations(access, visible, invisible, override) else rawAnnotations(visible, invisible)

    fun annotationMirror(node: AnnotationNode): ClsAnnotationMirror {
        val type = typeOfDescriptor(node.desc, null)
        val element = (type as? ClsDeclaredType)?.element
        val values = LinkedHashMap<ClsExecutableElement, ClsAnnotationValue>()
        val pairs = node.values.orEmpty()
        for (i in 0 until pairs.size / 2) {
            val name = pairs[2 * i] as String
            val method = element?.members?.firstOrNull { it is ClsExecutableElement && it.simpleName.contentEquals(name) } as? ClsExecutableElement
                ?: continue
            values[method] = annotationValue(pairs[2 * i + 1], method.returnType)
        }
        return ClsAnnotationMirror(this, type, values)
    }

    fun annotationValue(value: Any, expected: TypeMirror?): ClsAnnotationValue = ClsAnnotationValue(
        when (value) {
            is Type -> typeOfDescriptor(value.descriptor, null)
            is Array<*> -> enumConstant(value[0] as String, value[1] as String)
            is AnnotationNode -> annotationMirror(value)
            is List<*> -> {
                val component = (expected as? ClsArrayType)?.componentType
                value.map { annotationValue(it!!, component) }
            }
            is BooleanArray -> value.map { ClsAnnotationValue(it) }
            is ByteArray -> value.map { ClsAnnotationValue(it) }
            is CharArray -> value.map { ClsAnnotationValue(it) }
            is ShortArray -> value.map { ClsAnnotationValue(it) }
            is IntArray -> value.map { ClsAnnotationValue(it) }
            is LongArray -> value.map { ClsAnnotationValue(it) }
            is FloatArray -> value.map { ClsAnnotationValue(it) }
            is DoubleArray -> value.map { ClsAnnotationValue(it) }
            else -> if (expected != null && expected.kind.isPrimitive) coerceToKind(value, expected.kind) else value
        }
    )

    private fun enumConstant(descriptor: String, name: String): Element {
        val element = typeElement(Type.getType(descriptor).internalName)
        return element?.members?.firstOrNull { it.kind == ElementKind.ENUM_CONSTANT && it.simpleName.contentEquals(name) }
            ?: ClsVariableElement(this, element ?: missingClass(Type.getType(descriptor).internalName), name, ElementKind.ENUM_CONSTANT,
                                  Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, emptyList(),
                                  { typeOfDescriptor(descriptor, null) }, null)
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // Positions and documentation

    private fun registerPositions(node: ClassNode) {
        if (!registeredForPositions.add(node.name)) return
        lineMappings.registerClass(node)
        node.fields.forEach { lineMappings.registerField(node, it) }
        node.methods.forEach { lineMappings.registerMethod(node, it) }
    }

    private fun position(node: ClassNode) = registerPositions(node).let { lineMappings.getPosition(node) }
    private fun position(node: ClassNode, field: FieldNode) = registerPositions(node).let { lineMappings.getPosition(node, field) }
    private fun position(node: ClassNode, method: MethodNode) = registerPositions(node).let { lineMappings.getPosition(node, method) }

    /** The Kotlin file and offset of a module element, for messages. */
    fun positionOf(element: Element): String? {
        val position = when (element) {
            is ClsTypeElement -> if (element.isSource) position(element.node) else null
            is ClsExecutableElement -> if (element.owner.isSource) position(element.owner.node, element.method) else null
            is ClsVariableElement -> {
                val owner = element.enclosingElement
                val field = element.field
                when {
                    owner is ClsTypeElement && field != null && owner.isSource -> position(owner.node, field)
                    owner is ClsExecutableElement -> return positionOf(owner)
                    else -> null
                }
            }
            else -> null
        } ?: return null
        return position.path
    }

    fun docComment(element: Element): String? = when (element) {
        is ClsTypeElement -> element.irClass?.let { firInitializers.docComment(it) }
        is ClsExecutableElement -> element.origin?.let { firInitializers.docComment(it) }
        is ClsVariableElement -> element.field?.takeIf { element.kind == ElementKind.FIELD }
            ?.let { kaptContext.origins[it]?.declaration }?.let { firInitializers.docComment(it) }
        else -> null
    }

    override fun close() {
        classpath.close()
        jdk?.close()
    }

    companion object {
        const val NON_EXISTENT_CLASS = "error/NonExistentClass"

        private const val VISIBILITY_MASK = Opcodes.ACC_PUBLIC or Opcodes.ACC_PRIVATE or Opcodes.ACC_PROTECTED
        private const val CLASS_MASK = VISIBILITY_MASK or Opcodes.ACC_FINAL or Opcodes.ACC_ABSTRACT or Opcodes.ACC_STATIC
        private const val METHOD_MASK = VISIBILITY_MASK or Opcodes.ACC_FINAL or Opcodes.ACC_ABSTRACT or Opcodes.ACC_STATIC or
                Opcodes.ACC_SYNCHRONIZED or Opcodes.ACC_NATIVE or Opcodes.ACC_STRICT
        private const val FIELD_MASK = VISIBILITY_MASK or Opcodes.ACC_FINAL or Opcodes.ACC_STATIC or Opcodes.ACC_VOLATILE or
                Opcodes.ACC_TRANSIENT

        private val BLACKLISTED_ANNOTATIONS = listOf(
            "java.lang.Deprecated", "kotlin.Deprecated", "java.lang.Synthetic", "synthetic.kotlin.jvm.GeneratedByJvmOverloads",
        )

        private val JAVA_KEYWORDS = setOf(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue", "default", "do",
            "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if", "implements", "import", "instanceof",
            "int", "interface", "long", "native", "new", "package", "private", "protected", "public", "return", "short", "static",
            "strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void", "volatile", "while",
            "true", "false", "null", "_",
        )

        /** A constant as javac's `VarSymbol.getConstantValue` gives it for a field of type [descriptor]. */
        fun coerceConstant(value: Any, descriptor: String): Any? = when (descriptor) {
            "Z" -> when (value) { is Boolean -> value; is Number -> value.toInt() != 0; else -> null }
            "B" -> (value as? Number)?.toByte() ?: (value as? Char)?.code?.toByte()
            "S" -> (value as? Number)?.toShort() ?: (value as? Char)?.code?.toShort()
            "C" -> (value as? Char) ?: (value as? Number)?.toInt()?.toChar()
            "I" -> (value as? Number)?.toInt() ?: (value as? Char)?.code
            "J" -> (value as? Number)?.toLong() ?: (value as? Char)?.code?.toLong()
            "F" -> (value as? Number)?.toFloat() ?: (value as? Char)?.code?.toFloat()
            "D" -> (value as? Number)?.toDouble() ?: (value as? Char)?.code?.toDouble()
            "Ljava/lang/String;" -> value as? String
            else -> null
        }

        fun coerceToKind(value: Any, kind: TypeKind): Any = when (kind) {
            TypeKind.BOOLEAN -> coerceConstant(value, "Z")
            TypeKind.BYTE -> coerceConstant(value, "B")
            TypeKind.SHORT -> coerceConstant(value, "S")
            TypeKind.CHAR -> coerceConstant(value, "C")
            TypeKind.INT -> coerceConstant(value, "I")
            TypeKind.LONG -> coerceConstant(value, "J")
            TypeKind.FLOAT -> coerceConstant(value, "F")
            TypeKind.DOUBLE -> coerceConstant(value, "D")
            else -> value
        } ?: value
    }
}

/** Classes of the compile classpath, from jars and directories, first found wins. */
private class ClasspathIndex(roots: List<File>) : Closeable {
    private val jars = ArrayList<ZipFile>()
    private val dirs = ArrayList<File>()
    private val jarEntries: Map<String, ZipFile> by lazy {
        val result = HashMap<String, ZipFile>()
        for (jar in jars) {
            for (entry in jar.entries()) {
                val name = entry.name
                if (!name.endsWith(".class") || name.startsWith("META-INF/")) continue
                result.putIfAbsent(name.removeSuffix(".class"), jar)
            }
        }
        result
    }
    private val packagesInJars: Map<String, List<String>> by lazy { jarEntries.keys.groupBy { it.substringBeforeLast('/', "") } }

    init {
        for (root in roots) {
            when {
                root.isDirectory -> dirs += root
                root.isFile -> try {
                    jars += ZipFile(root)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun read(internalName: String): ByteArray? {
        for (dir in dirs) {
            val file = File(dir, "$internalName.class")
            if (file.isFile) return file.readBytes()
        }
        val jar = jarEntries[internalName] ?: return null
        return jar.getInputStream(jar.getEntry("$internalName.class")).use { it.readBytes() }
    }

    fun hasPackage(path: String): Boolean = path in packagesInJars || dirs.any { File(it, path).isDirectory }

    fun classesIn(path: String): List<String> {
        val result = ArrayList<String>(packagesInJars[path].orEmpty())
        for (dir in dirs) {
            File(dir, path).listFiles()?.filter { it.isFile && it.name.endsWith(".class") }
                ?.mapTo(result) { (if (path.isEmpty()) "" else "$path/") + it.name.removeSuffix(".class") }
        }
        return result
    }

    override fun close() {
        jars.forEach { it.close() }
    }
}

/** The classes of a JDK's runtime image (`jrt:/`), by package. */
private class JdkImage(private val fileSystem: FileSystem, private val ownsFileSystem: Boolean) : Closeable {
    private val moduleByPackage: Map<String, String> by lazy {
        val result = HashMap<String, String>()
        Files.newDirectoryStream(fileSystem.getPath("/packages")).use { packages ->
            for (pkg in packages) {
                val name = pkg.fileName.toString().removeSuffix("/").replace('.', '/')
                Files.newDirectoryStream(pkg).use { modules ->
                    modules.firstOrNull()?.let { result[name] = it.fileName.toString().removeSuffix("/") }
                }
            }
        }
        result
    }

    private fun pathOf(internalName: String): Path? {
        val module = moduleByPackage[internalName.substringBeforeLast('/', "")] ?: return null
        return fileSystem.getPath("/modules/$module/$internalName.class")
    }

    fun read(internalName: String): ByteArray? {
        val path = pathOf(internalName) ?: return null
        return if (Files.isRegularFile(path)) Files.readAllBytes(path) else null
    }

    fun hasPackage(path: String): Boolean = path in moduleByPackage

    fun classesIn(path: String): List<String> {
        val module = moduleByPackage[path] ?: return emptyList()
        val dir = fileSystem.getPath("/modules/$module/$path")
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.newDirectoryStream(dir).use { stream ->
            stream.map { it.fileName.toString() }.filter { it.endsWith(".class") && it != "module-info.class" }
                .map { "$path/" + it.removeSuffix(".class") }
        }
    }

    override fun close() {
        if (ownsFileSystem) fileSystem.close()
    }

    companion object {
        fun open(jdkHome: File?): JdkImage? = try {
            val runningHome = File(System.getProperty("java.home")).canonicalFile
            if (jdkHome == null || jdkHome.canonicalFile == runningHome) {
                JdkImage(FileSystems.getFileSystem(URI.create("jrt:/")), ownsFileSystem = false)
            } else {
                JdkImage(FileSystems.newFileSystem(URI.create("jrt:/"), mapOf("java.home" to jdkHome.absolutePath)), ownsFileSystem = true)
            }
        } catch (_: Exception) {
            null
        }
    }
}

