/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import com.juren233.hle.providers.applemusic.xposed.diagnostics.DexMethodWatchdog
import com.juren233.hle.providers.applemusic.xposed.diagnostics.DexResolutionSource
import com.juren233.hle.providers.applemusic.xposed.diagnostics.DexWatchdogEvent
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Debug-only bridge between Apple's independent DexKit resolver and the common watchdog. */
internal object AppleMusicDexKitWatchdog {
    private const val TIMEOUT_MS = 30_000L
    private const val MAX_DETAIL_LENGTH = 256
    private val EMPTY_KEYS = emptyArray<String>()

    private val watchdog = if (AppleProviderEnvironment.diagnosticsEnabled) {
        DexMethodWatchdog(::logEvent)
    } else {
        null
    }
    private val scheduler: ScheduledExecutorService? = if (AppleProviderEnvironment.diagnosticsEnabled) {
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "HLE-Apple-DexWatchdog").apply { isDaemon = true }
        }
    } else {
        null
    }
    private val executableKeys = ConcurrentHashMap<String, MutableSet<String>>()
    private val classKeys = ConcurrentHashMap<String, MutableSet<String>>()
    private val methodRecoveries = ConcurrentHashMap<String, MethodRecovery>()
    private val registryVersion = AtomicInteger(0)

    /**
     * 按 Hook 目标在安装期预绑定的零分配句柄：非 DexKit Hook 在热路径只做一次 volatile 版本号
     * 比较与空数组判零，彻底消除每次回调的 `Executable.toGenericString()` 反射与 `buildSet` 分配。
     */
    internal class ExecutableBinding(
        private val executable: Executable,
    ) {
        @Volatile
        private var cachedVersion: Int = -1

        @Volatile
        private var cachedKeys: Array<String> = EMPTY_KEYS

        private fun resolvedKeys(): Array<String> {
            val currentVersion = registryVersion.get()
            if (cachedVersion == currentVersion) return cachedKeys
            val keys = keysFor(executable)
            val snapshot = if (keys.isEmpty()) EMPTY_KEYS else keys.toTypedArray()
            cachedKeys = snapshot
            cachedVersion = currentVersion
            return snapshot
        }

        fun onCallback() {
            val activeWatchdog = watchdog ?: return
            val keys = resolvedKeys()
            for (index in keys.indices) {
                activeWatchdog.callback(keys[index])
            }
        }

        fun onValidationSuccess(detail: String) {
            val activeWatchdog = watchdog ?: return
            val keys = resolvedKeys()
            for (index in keys.indices) {
                activeWatchdog.validation(keys[index], true, detail)
            }
        }

        fun onValidationFailure(detail: String) {
            val activeWatchdog = watchdog
            val keys = resolvedKeys()
            if (activeWatchdog != null && keys.isNotEmpty()) {
                val bounded = detail.take(MAX_DETAIL_LENGTH)
                for (index in keys.indices) {
                    activeWatchdog.validation(keys[index], false, bounded)
                }
            }
            methodRecoveries[methodKey(executable)]
                ?.takeIf { recovery -> recovery.invalidated.compareAndSet(false, true) }
                ?.invalidate("first_invalid: $detail")
        }
    }

    fun bind(executable: Executable): ExecutableBinding = ExecutableBinding(executable)

    fun resolvedMethod(
        hookPoint: AppleMusicHookPoint,
        runtimeCacheKey: String,
        source: DexResolutionSource,
        cacheWritten: Boolean,
        method: Executable,
    ) {
        val cacheKey = "apple-method:$hookPoint"
        resolved(
            cacheKey = cacheKey,
            runtimeCacheKey = runtimeCacheKey,
            source = source,
            cacheWritten = cacheWritten,
            target = method.toGenericString(),
        )
        executableKeys.computeIfAbsent(methodKey(method)) { ConcurrentHashMap.newKeySet() }
            .add(cacheKey)
        registryVersion.incrementAndGet()
    }

    fun resolvedClass(
        hookPoint: AppleMusicHookPoint,
        templateClassName: String,
        runtimeCacheKey: String,
        source: DexResolutionSource,
        cacheWritten: Boolean,
        clazz: Class<*>,
    ) {
        val cacheKey = "apple-class:$hookPoint:$templateClassName"
        resolved(
            cacheKey = cacheKey,
            runtimeCacheKey = runtimeCacheKey,
            source = source,
            cacheWritten = cacheWritten,
            target = clazz.name,
        )
        classKeys.computeIfAbsent(clazz.name) { ConcurrentHashMap.newKeySet() }
            .add(cacheKey)
        registryVersion.incrementAndGet()
    }

    fun hookInstalled(executable: Executable) {
        keysFor(executable).forEach { key ->
            watchdog?.hookInstalled(key, executable.toGenericString())
        }
    }

    /**
     * Method fallback recovery is registered only for DexKit-resolved methods.  The callback is
     * deliberately one-shot per executable so an invalid candidate cannot cause a hook storm.
     */
    fun registerMethodRecovery(
        executable: Executable,
        invalidate: (String) -> Unit,
        retry: () -> Executable?,
    ) {
        if (!AppleProviderEnvironment.diagnosticsEnabled) return
        methodRecoveries[methodKey(executable)] = MethodRecovery(
            invalidate = invalidate,
            retry = retry,
        )
    }

    /** Report an installation failure and, at most once, return a replacement method. */
    fun hookInstallFailed(executable: Executable, error: Throwable): Executable? {
        keysFor(executable).forEach { key ->
            watchdog?.hookInstallFailed(
                cacheKey = key,
                target = executable.toGenericString(),
                detail = "${error.javaClass.simpleName}: ${error.message}".take(MAX_DETAIL_LENGTH),
            )
        }
        val recovery = methodRecoveries[methodKey(executable)] ?: return null
        if (!recovery.attempted.compareAndSet(false, true)) return null
        recovery.invalidate("hook_install_failed: ${error.javaClass.simpleName}: ${error.message}")
        return runCatching { recovery.retry() }
            .onFailure { throwable ->
                ProviderLogger.error("Apple Music DexKit 方法自修复解析失败", throwable)
            }
            .getOrNull()
            ?.takeIf { replacement -> methodKey(replacement) != methodKey(executable) }
    }

    fun callback(executable: Executable) {
        keysFor(executable).forEach { key -> watchdog?.callback(key) }
    }

    fun validation(executable: Executable, valid: Boolean, detail: String?) {
        keysFor(executable).forEach { key ->
            watchdog?.validation(key, valid, detail?.take(MAX_DETAIL_LENGTH))
        }
        if (!valid) {
            methodRecoveries[methodKey(executable)]
                ?.takeIf { recovery -> recovery.invalidated.compareAndSet(false, true) }
                ?.invalidate("first_invalid: ${detail.orEmpty()}")
        }
    }

    private fun resolved(
        cacheKey: String,
        runtimeCacheKey: String,
        source: DexResolutionSource,
        cacheWritten: Boolean,
        target: String,
    ) {
        val currentWatchdog = watchdog ?: return
        currentWatchdog.register(cacheKey, runtimeCacheKey)
        currentWatchdog.resolved(cacheKey, source, cacheWritten, target)
        scheduler?.schedule(
            { currentWatchdog.timeout(cacheKey) },
            TIMEOUT_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun keysFor(executable: Executable): Set<String> = buildSet {
        addAll(executableKeys[methodKey(executable)].orEmpty())
        addAll(classKeys[executable.declaringClass.name].orEmpty())
    }

    private data class MethodRecovery(
        val invalidate: (String) -> Unit,
        val retry: () -> Executable?,
        val attempted: AtomicBoolean = AtomicBoolean(false),
        val invalidated: AtomicBoolean = AtomicBoolean(false),
    )

    private fun methodKey(executable: Executable): String = executable.toGenericString()

    private fun logEvent(event: DexWatchdogEvent) {
        val detail = event.detail
            ?.replace('\n', ' ')
            ?.replace('\r', ' ')
            ?.take(MAX_DETAIL_LENGTH)
        ProviderLogger.diagnostic(
            "[AppleDexWatchdog] stage=${event.stage}, result=${event.result}, " +
                "key=${event.cacheKey}, runtimeKey=${event.runtimeCacheKey}, " +
                "source=${event.source?.name?.lowercase()}, " +
                "cacheWritten=${event.cacheWritten}, hookInstalled=${event.hookInstalled}, " +
                "callbackCount=${event.callbackCount}, validationCount=${event.validationCount}, " +
                "validObserved=${event.validObserved}, target=${event.target}, detail=$detail",
        )
    }
}
