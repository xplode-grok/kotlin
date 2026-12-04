/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.kapt.classfileapt

import javax.lang.model.element.AnnotationMirror
import javax.lang.model.element.Element
import javax.lang.model.type.*

internal abstract class ClsTypeMirror : TypeMirror {
    override fun getAnnotationMirrors(): List<AnnotationMirror> = emptyList()
    override fun <A : Annotation?> getAnnotation(annotationType: Class<A>?): A? = null

    @Suppress("UNCHECKED_CAST")
    override fun <A : Annotation?> getAnnotationsByType(annotationType: Class<A>): Array<A> =
        java.lang.reflect.Array.newInstance(annotationType, 0) as Array<A>
}

internal class ClsDeclaredType(
    val element: ClsTypeElement,
    private val arguments: List<TypeMirror>,
    private val enclosing: TypeMirror,
) : ClsTypeMirror(), DeclaredType {
    override fun getKind(): TypeKind = TypeKind.DECLARED
    override fun asElement(): ClsTypeElement = element
    override fun getEnclosingType(): TypeMirror = enclosing
    override fun getTypeArguments(): List<TypeMirror> = arguments
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitDeclared(this, p)

    override fun toString(): String = buildString {
        val outer = enclosing
        if (outer is ClsDeclaredType && outer.typeArguments.isNotEmpty()) {
            append(outer).append('.').append(element.simpleName)
        } else {
            append(element.qualifiedName.toString().ifEmpty { element.simpleName.toString() })
        }
        if (arguments.isNotEmpty()) arguments.joinTo(this, ",", "<", ">")
    }
}

/** A type whose class is not found; javac's error type. */
internal class ClsErrorType(val name: String, private val errorElement: ClsTypeElement?) : ClsTypeMirror(), ErrorType {
    override fun getKind(): TypeKind = TypeKind.ERROR
    override fun asElement(): Element? = errorElement
    override fun getEnclosingType(): TypeMirror = ClsNoType.NONE
    override fun getTypeArguments(): List<TypeMirror> = emptyList()
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitError(this, p)
    override fun toString(): String = name
}

internal class ClsArrayType(private val component: TypeMirror) : ClsTypeMirror(), ArrayType {
    override fun getKind(): TypeKind = TypeKind.ARRAY
    override fun getComponentType(): TypeMirror = component
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitArray(this, p)
    override fun toString(): String = "$component[]"
}

internal class ClsPrimitiveType private constructor(private val kind: TypeKind) : ClsTypeMirror(), PrimitiveType {
    override fun getKind(): TypeKind = kind
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitPrimitive(this, p)
    override fun toString(): String = kind.name.lowercase()

    companion object {
        private val byKind = TypeKind.values().filter { it.isPrimitive }.associateWith { ClsPrimitiveType(it) }
        fun of(kind: TypeKind): ClsPrimitiveType = byKind.getValue(kind)

        fun ofDescriptor(c: Char): TypeMirror = if (c == 'V') ClsNoType.VOID else {
            val type = ClsPrimitive.entries.firstOrNull { it.desc == c.toString() } ?: error("Not a primitive descriptor: $c")
            of(TypeKind.valueOf(type.name))
        }
    }
}

/** The compiler's `JvmPrimitiveType`, which the kapt worker lacks. */
internal enum class ClsPrimitive(val desc: String, val wrapper: String) {
    BOOLEAN("Z", "java.lang.Boolean"),
    CHAR("C", "java.lang.Character"),
    BYTE("B", "java.lang.Byte"),
    SHORT("S", "java.lang.Short"),
    INT("I", "java.lang.Integer"),
    FLOAT("F", "java.lang.Float"),
    LONG("J", "java.lang.Long"),
    DOUBLE("D", "java.lang.Double"),
}

internal class ClsNoType private constructor(private val kind: TypeKind) : ClsTypeMirror(), NoType {
    override fun getKind(): TypeKind = kind
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitNoType(this, p)
    override fun toString(): String = when (kind) {
        TypeKind.VOID -> "void"
        TypeKind.PACKAGE -> "package"
        else -> "none"
    }

    companion object {
        val NONE = ClsNoType(TypeKind.NONE)
        val VOID = ClsNoType(TypeKind.VOID)
        val PACKAGE = ClsNoType(TypeKind.PACKAGE)
    }
}

internal object ClsNullType : ClsTypeMirror(), NullType {
    override fun getKind(): TypeKind = TypeKind.NULL
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitNull(this, p)
    override fun toString(): String = "<nulltype>"
}

internal class ClsTypeVariable(val element: ClsTypeParameterElement) : ClsTypeMirror(), TypeVariable {
    override fun getKind(): TypeKind = TypeKind.TYPEVAR
    override fun asElement(): ClsTypeParameterElement = element
    override fun getUpperBound(): TypeMirror {
        val bounds = element.declaredBounds
        return when (bounds.size) {
            0 -> element.env.objectType()
            1 -> bounds.single()
            else -> ClsIntersectionType(bounds)
        }
    }

    override fun getLowerBound(): TypeMirror = ClsNullType
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitTypeVariable(this, p)
    override fun toString(): String = element.simpleName.toString()
}

internal class ClsWildcardType(private val extendsBound: TypeMirror?, private val superBound: TypeMirror?) : ClsTypeMirror(), WildcardType {
    override fun getKind(): TypeKind = TypeKind.WILDCARD
    override fun getExtendsBound(): TypeMirror? = extendsBound
    override fun getSuperBound(): TypeMirror? = superBound
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitWildcard(this, p)
    override fun toString(): String = when {
        extendsBound != null -> "? extends $extendsBound"
        superBound != null -> "? super $superBound"
        else -> "?"
    }
}

internal class ClsIntersectionType(private val bounds: List<TypeMirror>) : ClsTypeMirror(), IntersectionType {
    override fun getKind(): TypeKind = TypeKind.INTERSECTION
    override fun getBounds(): List<TypeMirror> = bounds
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitIntersection(this, p)
    override fun toString(): String = bounds.joinToString("&")
}

internal class ClsExecutableType(
    private val typeVariables: List<TypeVariable>,
    private val parameterTypes: List<TypeMirror>,
    private val returnType: TypeMirror,
    private val thrownTypes: List<TypeMirror>,
) : ClsTypeMirror(), ExecutableType {
    override fun getKind(): TypeKind = TypeKind.EXECUTABLE
    override fun getTypeVariables(): List<TypeVariable> = typeVariables
    override fun getReturnType(): TypeMirror = returnType
    override fun getParameterTypes(): List<TypeMirror> = parameterTypes
    override fun getReceiverType(): TypeMirror = ClsNoType.NONE
    override fun getThrownTypes(): List<TypeMirror> = thrownTypes
    override fun <R, P> accept(v: TypeVisitor<R, P>, p: P): R = v.visitExecutable(this, p)
    override fun toString(): String = buildString {
        if (typeVariables.isNotEmpty()) typeVariables.joinTo(this, ",", "<", ">")
        parameterTypes.joinTo(this, ",", "(", ")")
        append(returnType)
    }
}
