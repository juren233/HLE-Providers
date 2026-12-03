/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.qqmusic

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderApplicationCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderConstructorCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderConstructorTarget
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexMethodQuery
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexMethodsCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderHost
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMetadataCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodResultCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodTarget
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderPlaybackStateCallback
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.provider.RemotePlayer
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe

class QQMusicDisplayPreferenceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `provider registration does not eagerly open QQ preferences`() {
        val fixture = Fixture(temporaryFolder.newFolder())

        fixture.runtime.start()

        assertEquals(1, fixture.registerCount)
        assertTrue(
            "启动时读取宿主偏好会抢在 QQ 初始化前创建 qqmusicplayer MMKV",
            fixture.preferenceRequests.isEmpty(),
        )
        assertTrue(fixture.displayEvents.isEmpty())
    }

    @Test
    fun `display refresh still applies the latest translation and roma switches`() {
        val fixture = Fixture(
            filesDir = temporaryFolder.newFolder(),
            showTranslation = false,
            showRoma = true,
        )

        // onMetadata 仍逐次调用这个原入口；连续刷新两次，防止移除启动读取后偏好被缓存成初始值。
        fixture.runtime.refreshDisplayPreference(fixture.provider)
        fixture.setDisplayPreferences(showTranslation = true, showRoma = false)
        fixture.runtime.refreshDisplayPreference(fixture.provider)

        assertEquals(
            listOf(
                "qqmusicplayer" to Context.MODE_PRIVATE,
                "qqmusicplayer" to Context.MODE_PRIVATE,
            ),
            fixture.preferenceRequests,
        )
        assertEquals(
            listOf(
                "translation=false",
                "roma=true",
                "translation=true",
                "roma=false",
            ),
            fixture.displayEvents,
        )
    }

    private class TestContentResolver : ContentResolver(null)

    private class TestApplication : Application() {
        lateinit var testFilesDir: File
        lateinit var testContentResolver: ContentResolver
        lateinit var testPreferences: SharedPreferences
        lateinit var preferenceRequests: MutableList<Pair<String, Int>>

        override fun getFilesDir(): File = testFilesDir

        override fun getContentResolver(): ContentResolver = testContentResolver

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            preferenceRequests += name to mode
            return testPreferences
        }
    }

    private class TestHost : OfficialProviderHost {
        override val packageName = QQMusicRuntimePlan.HD_PACKAGE
        override val processName = QQMusicRuntimePlan.HD_PACKAGE

        override fun hookApplication(callback: OfficialProviderApplicationCallback) =
            error("Unexpected host call: hookApplication")

        override fun hookMediaSession(
            playbackStateCallback: OfficialProviderPlaybackStateCallback,
            metadataCallback: OfficialProviderMetadataCallback,
        ) = error("Unexpected host call: hookMediaSession")

        override fun hookAfterMethod(
            target: OfficialProviderMethodTarget,
            callback: OfficialProviderMethodCallback,
        ) = error("Unexpected host call: hookAfterMethod")

        override fun hookMethodResult(
            target: OfficialProviderMethodTarget,
            callback: OfficialProviderMethodResultCallback,
        ) = error("Unexpected host call: hookMethodResult")

        override fun hookAfterConstructor(
            target: OfficialProviderConstructorTarget,
            callback: OfficialProviderConstructorCallback,
        ) = error("Unexpected host call: hookAfterConstructor")

        override fun hookAfterDexMethod(
            application: Application,
            query: OfficialProviderDexMethodQuery,
            callback: OfficialProviderMethodCallback,
        ) = error("Unexpected host call: hookAfterDexMethod")

        override fun resolveDexMethods(
            application: Application,
            queries: List<OfficialProviderDexMethodQuery>,
            callback: OfficialProviderDexMethodsCallback,
        ) = error("Unexpected host call: resolveDexMethods")
    }

    private class Fixture(
        filesDir: File,
        showTranslation: Boolean = false,
        showRoma: Boolean = false,
    ) {
        val preferenceRequests = mutableListOf<Pair<String, Int>>()
        val displayEvents = mutableListOf<String>()
        var registerCount = 0
        private val preferenceValues = mutableMapOf(
            "showtranslyric" to showTranslation,
            "showromalyric" to showRoma,
        )

        private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
            isAccessible = true
            get(null) as Unsafe
        }
        private val preferences = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getBoolean" -> preferenceValues[args[0] as String] as? Boolean ?: args[1] as Boolean
                "toString" -> "FakeSharedPreferences"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args[0]
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
        val application = (unsafe.allocateInstance(TestApplication::class.java) as TestApplication).apply {
            testFilesDir = filesDir
            testContentResolver = unsafe.allocateInstance(TestContentResolver::class.java) as ContentResolver
            testPreferences = preferences
            preferenceRequests = this@Fixture.preferenceRequests
        }
        private val player = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(RemotePlayer::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "setDisplayTranslation" -> {
                    displayEvents += "translation=${args[0]}"
                    true
                }
                "setDisplayRoma" -> {
                    displayEvents += "roma=${args[0]}"
                    true
                }
                "toString" -> "FakeRemotePlayer"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args[0]
                else -> error("Unexpected player call: ${method.name}")
            }
        } as RemotePlayer
        val provider = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(LyriconProvider::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "register" -> {
                    registerCount++
                    true
                }
                "getPlayer" -> player
                "toString" -> "FakeLyriconProvider"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args[0]
                else -> error("Unexpected provider call: ${method.name}")
            }
        } as LyriconProvider
        private val host = TestHost()
        val runtime = QQMusicPluginEntry.QQRuntime(
            application = application,
            host = host,
            playerPackage = QQMusicRuntimePlan.HD_PACKAGE,
            providerFactory = { provider },
        )

        fun setDisplayPreferences(showTranslation: Boolean, showRoma: Boolean) {
            preferenceValues["showtranslyric"] = showTranslation
            preferenceValues["showromalyric"] = showRoma
        }
    }
}
