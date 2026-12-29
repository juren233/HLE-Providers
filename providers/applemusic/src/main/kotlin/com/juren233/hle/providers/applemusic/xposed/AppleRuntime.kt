/*
 * Copyright 2026 Proify, Tomakino, juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

internal object ProviderLogger {
    private const val TAG = "AppleMusicProvider"

    fun debug(message: String) {
        if (!AppleProviderEnvironment.diagnosticsEnabled) return
        AppleMainThreadCost.timeLog {
            runCatching { Log.d(TAG, message) }
            AppleProviderEnvironment.reportDiagnostic(TAG, message)
        }
    }

    fun diagnostic(message: String) {
        if (!AppleProviderEnvironment.diagnosticsEnabled) return
        AppleMainThreadCost.timeLog {
            runCatching { Log.i(TAG, "[debug] $message") }
            AppleProviderEnvironment.reportDiagnostic(TAG, "[debug] $message")
        }
    }

    fun info(message: String) {
        if (!AppleProviderEnvironment.diagnosticsEnabled) return
        AppleMainThreadCost.timeLog {
            runCatching { Log.i(TAG, message) }
            AppleProviderEnvironment.reportDiagnostic(TAG, message)
        }
    }

    fun error(message: String, throwable: Throwable? = null) {
        runCatching { Log.e(TAG, message, throwable) }
    }
}

/**
 * The host's `RecyclerView.Adapter#notifyItemChanged(int)` from the version profile. Apple Music
 * ships an R8-renamed androidx, so the public name does not exist at runtime. Null for versions
 * without an exact target; callers then fall back to the public name.
 */
internal fun AppleMusicProviderRuntime.profiledRecyclerNotifyItemChanged(): Method? {
    val point = AppleMusicHookPoint.RECYCLER_NOTIFY_ITEM_CHANGED
    return if (AppleMusicHookProfiles.exactTargets(hookResolver.version, point).isEmpty()) null
    else hookResolver.resolveMethod(point).method
}

internal fun findUniqueProfiledMethod(
    clazz: Class<*>,
    target: AppleMusicHookTarget,
): Method? = clazz.declaredMethods
    .asSequence()
    .filter { method -> target.includeSynthetic || (!method.isSynthetic && !method.isBridge) }
    .filter { method -> target.methodName == null || method.name == target.methodName }
    .filter { method -> target.parameterCount == null || method.parameterCount == target.parameterCount }
    .filter { method ->
        val expected = target.parameterTypeNames
        expected == null || (
            expected.size == method.parameterTypes.size &&
                expected.indices.all { index ->
                    expected[index] == null || expected[index] == method.parameterTypes[index].name
                }
            )
    }
    .filter { method -> target.returnTypeName == null || method.returnType.name == target.returnTypeName }
    .filter { method -> target.isStatic == null || Modifier.isStatic(method.modifiers) == target.isStatic }
    .singleOrNull()
    ?.apply { isAccessible = true }

internal object AppleReflection {
    private class CachedIndexedMethod(
        val method: Method,
        val takesLong: Boolean,
    )

    private val methodsByClass =
        ConcurrentHashMap<Class<*>, Map<String, List<Method>>>()
    private val fieldsByClass =
        ConcurrentHashMap<Class<*>, Map<String, Field>>()
    private val hierarchyFieldsByClass =
        ConcurrentHashMap<Class<*>, List<Field>>()
    private val zeroArgMethodsByClass =
        ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, Method>>()
    private val missingZeroArgMethodsByClass =
        ConcurrentHashMap<Class<*>, MutableSet<String>>()
    private val indexedMethodsByClass =
        ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, CachedIndexedMethod>>()
    private val missingIndexedMethodsByClass =
        ConcurrentHashMap<Class<*>, MutableSet<String>>()

    /**
     * 类及其父类声明的全部字段，顺序同自身到父类逐级 `declaredFields`。
     * 运行期回调按类型找字段时用它代替每次重新反射整条继承链。
     */
    fun hierarchyFields(clazz: Class<*>): List<Field> =
        hierarchyFieldsByClass.computeIfAbsent(clazz) { owner ->
            generateSequence(owner) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .toList()
        }

    fun findMethod(
        clazz: Class<*>,
        name: String,
        parameterCount: Int? = null,
        parameterTypes: List<Class<*>>? = null
    ): Method {
        val method = methodsNamed(clazz, name).firstOrNull { candidate ->
            candidate.name == name &&
                (parameterCount == null || candidate.parameterCount == parameterCount) &&
                (parameterTypes == null || candidate.parameterTypes.contentEquals(parameterTypes.toTypedArray()))
        } ?: throw NoSuchMethodException(
            "${clazz.name}#$name/${parameterCount ?: parameterTypes?.size ?: "*"}"
        )
        method.isAccessible = true
        return method
    }

    fun call(instance: Any, name: String, vararg args: Any?): Any? {
        if (args.isEmpty()) return zeroArgMethod(instance.javaClass, name).invoke(instance)
        val method = methodsNamed(instance.javaClass, name).firstOrNull { candidate ->
            parametersMatch(candidate.parameterTypes, args)
        } ?: throw NoSuchMethodException("${instance.javaClass.name}#$name/${args.size}")
        method.isAccessible = true
        return method.invoke(instance, *args)
    }

    /**
     * 无参可选调用：方法不存在时直接返回 null 并按 `(Class, name)` 负缓存，
     * 彻底消除热路径反复抛出 `NoSuchMethodException` 捕获异常栈的开销。
     */
    fun callOrNull(instance: Any, name: String): Any? {
        val method = zeroArgMethodOrNull(instance.javaClass, name) ?: return null
        return runCatching { method.invoke(instance) }.getOrNull()
    }

    /**
     * 调用接收单个整数下标（`int` 或 `long`）的方法，按 `(Class, name)` 缓存实际参数类型，
     * 消除热路径先试 `Long` 抛 `NoSuchMethodException` 再回退 `Int` 的异常栈开销。
     */
    fun callIndexed(instance: Any, name: String, index: Int): Any? {
        val clazz = instance.javaClass
        val cached = indexedMethod(clazz, name)
            ?: throw NoSuchMethodException("${clazz.name}#$name/(int|long)")
        return if (cached.takesLong) {
            cached.method.invoke(instance, index.toLong())
        } else {
            cached.method.invoke(instance, index)
        }
    }

    private fun indexedMethod(clazz: Class<*>, name: String): CachedIndexedMethod? {
        indexedMethodsByClass[clazz]?.get(name)?.let { return it }
        if (missingIndexedMethodsByClass[clazz]?.contains(name) == true) return null
        val candidates = methodsNamed(clazz, name)
        var intMatch: Method? = null
        var longMatch: Method? = null
        for (candidate in candidates) {
            if (Modifier.isStatic(candidate.modifiers) || candidate.parameterCount != 1) continue
            when (candidate.parameterTypes[0]) {
                Int::class.javaPrimitiveType -> if (intMatch == null) intMatch = candidate
                Long::class.javaPrimitiveType -> if (longMatch == null) longMatch = candidate
            }
        }
        val resolved = when {
            intMatch != null -> CachedIndexedMethod(
                method = intMatch.apply { isAccessible = true },
                takesLong = false,
            )
            longMatch != null -> CachedIndexedMethod(
                method = longMatch.apply { isAccessible = true },
                takesLong = true,
            )
            else -> null
        }
        if (resolved != null) {
            indexedMethodsByClass.computeIfAbsent(clazz) { ConcurrentHashMap() }[name] = resolved
            return resolved
        }
        missingIndexedMethodsByClass
            .computeIfAbsent(clazz) { Collections.newSetFromMap(ConcurrentHashMap()) }
            .add(name)
        return null
    }

    fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
        val method = methodsNamed(clazz, name).firstOrNull { candidate ->
            Modifier.isStatic(candidate.modifiers) &&
                parametersMatch(candidate.parameterTypes, args)
        } ?: throw NoSuchMethodException("${clazz.name}#$name/${args.size}")
        method.isAccessible = true
        return method.invoke(null, *args)
    }

    fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        val constructor = clazz.declaredConstructors.firstOrNull { candidate ->
            parametersMatch(candidate.parameterTypes, args)
        } ?: throw NoSuchMethodException("${clazz.name}<init>/${args.size}")
        @Suppress("UNCHECKED_CAST")
        (constructor as Constructor<Any>).isAccessible = true
        return constructor.newInstance(*args)
    }

    fun field(instance: Any, name: String): Any? {
        val field = findField(instance.javaClass, name)
        field.isAccessible = true
        return field.get(instance)
    }

    fun setField(instance: Any, name: String, value: Any?) {
        val field = findField(instance.javaClass, name)
        field.isAccessible = true
        field.set(instance, value)
    }

    fun intField(instance: Any, name: String): Int {
        val field = findField(instance.javaClass, name)
        field.isAccessible = true
        return field.getInt(instance)
    }

    private fun findField(clazz: Class<*>, name: String): Field {
        return fieldsByClass.computeIfAbsent(clazz, ::indexFields)[name]
            ?: throw NoSuchFieldException("${clazz.name}#$name")
    }

    /** 无参调用的匹配只看参数个数，结果按类与名称缓存，并只设置一次可访问。 */
    private fun zeroArgMethodOrNull(clazz: Class<*>, name: String): Method? {
        zeroArgMethodsByClass[clazz]?.get(name)?.let { return it }
        if (missingZeroArgMethodsByClass[clazz]?.contains(name) == true) return null
        val found = methodsNamed(clazz, name).firstOrNull { it.parameterCount == 0 }
        if (found != null) {
            found.isAccessible = true
            zeroArgMethodsByClass.computeIfAbsent(clazz) { ConcurrentHashMap() }[name] = found
            return found
        }
        missingZeroArgMethodsByClass
            .computeIfAbsent(clazz) { Collections.newSetFromMap(ConcurrentHashMap()) }
            .add(name)
        return null
    }

    private fun zeroArgMethod(clazz: Class<*>, name: String): Method =
        zeroArgMethodOrNull(clazz, name)
            ?: throw NoSuchMethodException("${clazz.name}#$name/0")

    private fun methodsNamed(clazz: Class<*>, name: String): List<Method> =
        methodsByClass.computeIfAbsent(clazz) { owner ->
            AppleStartupResolveCost.time(AppleStartupResolveCost.Kind.REFLECTION_INDEX) { indexMethods(owner) }
        }[name].orEmpty()

    private fun indexMethods(clazz: Class<*>): Map<String, List<Method>> {
        val methods = LinkedHashMap<String, MutableList<Method>>()
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.forEach { method ->
                methods.getOrPut(method.name) { ArrayList() }.add(method)
            }
            current = current.superclass
        }
        return methods
    }

    private fun indexFields(clazz: Class<*>): Map<String, Field> {
        val fields = LinkedHashMap<String, Field>()
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredFields.forEach { field -> fields.putIfAbsent(field.name, field) }
            current = current.superclass
        }
        return fields
    }

    private fun parametersMatch(types: Array<Class<*>>, args: Array<out Any?>): Boolean {
        if (types.size != args.size) return false
        return types.indices.all { index ->
            val argument = args[index] ?: return@all !types[index].isPrimitive
            boxed(types[index]).isAssignableFrom(argument.javaClass)
        }
    }

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        java.lang.Boolean.TYPE -> Boolean::class.javaObjectType
        java.lang.Byte.TYPE -> Byte::class.javaObjectType
        java.lang.Character.TYPE -> Char::class.javaObjectType
        java.lang.Short.TYPE -> Short::class.javaObjectType
        java.lang.Integer.TYPE -> Int::class.javaObjectType
        java.lang.Long.TYPE -> Long::class.javaObjectType
        java.lang.Float.TYPE -> Float::class.javaObjectType
        java.lang.Double.TYPE -> Double::class.javaObjectType
        else -> type
    }
}
