/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed.hooks

import com.juren233.hyperlyricsenhanced.provider.OfficialProviderCall
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderInterceptor
import java.io.IOException
import java.lang.reflect.Executable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleHookRegistrarTest {

    @Test
    fun `callback tracer deduplicates each module and executable pair`() {
        val firstCallbacks = mutableListOf<String>()
        val scopes = mutableListOf<String>()
        var delegateCalls = 0
        val tracer = AppleHookCallbackTracer(
            withModule = { moduleId, block ->
                scopes += "enter:$moduleId"
                try {
                    block()
                } finally {
                    scopes += "exit:$moduleId"
                }
            },
            onFirstCallback = { moduleId, executable ->
                firstCallbacks += "$moduleId:${executable.name}"
            },
        )
        val delegate = object : OfficialProviderInterceptor {
            override fun intercept(chain: OfficialProviderCall): Any? {
                delegateCalls += 1
                return chain.proceed()
            }
        }
        val firstModuleHook = tracer.wrap("module-a", TEST_EXECUTABLE, delegate)
        val secondModuleHook = tracer.wrap("module-b", TEST_EXECUTABLE, delegate)

        assertEquals("original", firstModuleHook.intercept(chain()))
        assertEquals("original", firstModuleHook.intercept(chain()))
        assertEquals("original", secondModuleHook.intercept(chain()))

        assertEquals(listOf("module-a:toString", "module-b:toString"), firstCallbacks)
        assertEquals(3, delegateCalls)
        assertEquals(
            listOf(
                "enter:module-a",
                "exit:module-a",
                "enter:module-a",
                "exit:module-a",
                "enter:module-b",
                "exit:module-b",
            ),
            scopes,
        )
    }

    @Test
    fun `callbacks in the same module are tracked separately for each executable`() {
        val hits = mutableListOf<String>()
        val tracer = AppleHookCallbackTracer(
            withModule = { _, block -> block() },
            onFirstCallback = { _, executable -> hits += executable.name },
        )
        val delegate = object : OfficialProviderInterceptor {
            override fun intercept(chain: OfficialProviderCall): Any? = chain.proceed()
        }
        val first = tracer.wrap("queue", TEST_EXECUTABLE, delegate)
        val second = tracer.wrap("queue", Any::class.java.getDeclaredMethod("hashCode"), delegate)
        first.intercept(chain())
        second.intercept(chain())
        first.intercept(chain())
        second.intercept(chain())
        assertEquals(listOf("toString", "hashCode"), hits)
    }

    @Test
    fun `original proceed failure does not mark DexKit validation invalid`() {
        val validations = mutableListOf<Boolean>()
        val originalFailure = IOException("stream was reset: CANCEL")
        val tracer = AppleHookCallbackTracer(
            withModule = { _, block -> block() },
            onFirstCallback = { _, _ -> },
            onValidation = { _, valid, _ -> validations += valid },
        )
        val wrapped = tracer.wrap(
            "hookAmpApiHttpLocalization",
            TEST_EXECUTABLE,
            object : OfficialProviderInterceptor {
                override fun intercept(chain: OfficialProviderCall): Any? = chain.proceed()
            },
        )

        val thrown = runCatching { wrapped.intercept(chain(failure = originalFailure)) }.exceptionOrNull()

        assertSame(originalFailure, thrown)
        assertTrue(validations.isEmpty())
    }

    @Test
    fun `plugin callback failure before or after proceed still marks DexKit validation invalid`() {
        val validations = mutableListOf<Boolean>()
        val tracer = AppleHookCallbackTracer(
            withModule = { _, block -> block() },
            onFirstCallback = { _, _ -> },
            onValidation = { _, valid, _ -> validations += valid },
        )
        val beforeFailure = IllegalStateException("before-boom")
        val wrappedBefore = tracer.wrap(
            "module-before",
            TEST_EXECUTABLE,
            object : OfficialProviderInterceptor {
                override fun intercept(chain: OfficialProviderCall): Any? {
                    throw beforeFailure
                }
            },
        )
        assertSame(beforeFailure, runCatching { wrappedBefore.intercept(chain()) }.exceptionOrNull())

        val afterOriginal = IOException("stream was reset: CANCEL")
        val pluginAfter = IllegalStateException("plugin-override-boom")
        val wrappedAfter = tracer.wrap(
            "module-after",
            TEST_EXECUTABLE,
            object : OfficialProviderInterceptor {
                override fun intercept(chain: OfficialProviderCall): Any? {
                    try {
                        return chain.proceed()
                    } catch (_: IOException) {
                        throw pluginAfter
                    }
                }
            },
        )
        assertSame(
            pluginAfter,
            runCatching { wrappedAfter.intercept(chain(failure = afterOriginal)) }.exceptionOrNull(),
        )
        assertEquals(listOf(false, false), validations)
    }

    @Test
    fun `dex method watchdog fast path emits firstProbe and firstValid once across repeated validations`() {
        val events = mutableListOf<Pair<String, String>>()
        val watchdog = com.juren233.hle.providers.applemusic.xposed.diagnostics.DexMethodWatchdog { event ->
            events += event.stage to event.result
        }
        watchdog.register("k1", "rk1")
        watchdog.callback("k1")
        repeat(50) {
            watchdog.validation("k1", true, "ok")
        }
        assertEquals(
            listOf(
                "firstCallback" to "observed",
                "firstProbe" to "valid",
                "firstValid" to "valid",
            ),
            events,
        )
        val snap = watchdog.snapshot("k1")
        assertEquals(50L, snap?.validationCount)
        assertEquals(true, snap?.validObserved)
    }

    private fun chain(failure: Throwable? = null): OfficialProviderCall = object : OfficialProviderCall {
        override val executable: Executable = TEST_EXECUTABLE
        override val thisObject: Any? = null
        override val args: List<Any?> = emptyList()

        override fun proceed(): Any? {
            failure?.let { throw it }
            return "original"
        }

        override fun proceed(args: Array<out Any?>): Any? = proceed()

        override fun proceedWith(thisObject: Any): Any? = proceed()

        override fun proceedWith(thisObject: Any, args: Array<out Any?>): Any? = proceed()
    }

    private companion object {
        val TEST_EXECUTABLE: Executable = Any::class.java.getDeclaredMethod("toString")
    }
}
