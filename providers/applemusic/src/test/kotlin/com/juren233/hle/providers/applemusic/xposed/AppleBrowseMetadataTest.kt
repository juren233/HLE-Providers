/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 */
package com.juren233.hle.providers.applemusic.xposed

import android.app.Application
import com.juren233.hyperlyricsenhanced.contract.AppleMusicPreferenceKeys
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderApplicationCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderCall
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderConstructorCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderConstructorTarget
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexMethodQuery
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexMethodsCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderHookHandle
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderHost
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderInterceptor
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMetadataCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodResultCallback
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodTarget
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderPlaybackStateCallback
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.Files
import javax.tools.ToolProvider
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe

class AppleBrowseMetadataTest {
    private fun alias(name: String) = Alias("", name, "zh-Hans-CN")

    @Test fun `station source selection covers primary fallback both and neither`() {
        assertEquals("薛之谦", stationDisplayTitle("Joker Xue", "薛之谦", null))
        assertEquals("薛之謙", stationDisplayTitle("Joker Xue", null, "薛之謙"))
        assertEquals("薛之谦", stationDisplayTitle("Joker Xue", "薛之谦", "薛之謙"))
        assertEquals("Joker Xue", stationDisplayTitle("Joker Xue", null, null))
        assertEquals("Joker Xue", stationDisplayTitle("Joker Xue", " ", ""))
    }

    @Test fun `late original invalidates a card even when fallback already rendered`() {
        val registry = AppleBrowseScopeRegistry()
        val card = Any()
        registry.record("station:ra.123", card, "Joker Xue")
        assertEquals(listOf(card), registry.changed("station:ra.123", "薛之謙"))
        assertEquals(listOf(card), registry.changed("station:ra.123", "薛之谦"))
        assertTrue(registry.changed("station:ra.123", "薛之谦").isEmpty())
    }

    @Test fun `same artist spelling without reciprocal station identity is rejected`() {
        assertNull(verifiedStationArtist("ra.10", listOf(AppleStationArtistCandidate("10", "Joker Xue", setOf("ra.20")))))
        assertNull(verifiedStationArtist("ra.10", listOf(AppleStationArtistCandidate("10", "Joker Xue", emptySet()))))
    }

    @Test fun `station numeric suffix is not an artist identity`() {
        val actual = AppleStationArtistCandidate("777", "Joker Xue", setOf("ra.10"))
        assertEquals(actual, verifiedStationArtist("ra.10", listOf(AppleStationArtistCandidate("10", "Joker Xue", setOf("ra.11")), actual)))
    }

    @Test fun `multiple reciprocal artist identities are rejected`() {
        assertNull(verifiedStationArtist("ra.10", listOf(
            AppleStationArtistCandidate("11", "One", setOf("ra.10")),
            AppleStationArtistCandidate("12", "Two", setOf("ra.10")),
        )))
    }

    @Test fun `a repeated candidate with the same exact identity is not ambiguous`() {
        val artist = AppleStationArtistCandidate("11", "One", setOf("ra.10"))
        assertEquals(artist, verifiedStationArtist("ra.10", listOf(artist, artist)))
    }

    @Test fun `invalid and library artist IDs do not become catalog artists`() {
        listOf("", "l.111", "ra.10", "11x").forEach { id ->
            assertNull(verifiedStationArtist("ra.10", listOf(AppleStationArtistCandidate(id, "One", setOf("ra.10")))))
        }
    }

    @Test fun `direct artist substitution only covers a proven plain artist title`() {
        assertEquals("薛之谦", stationOriginalTitle("Joker Xue", "Joker Xue", alias("薛之谦")))
        assertNull(stationOriginalTitle("Joker Xue and friends", "Joker Xue", alias("薛之谦")))
        assertNull(stationOriginalTitle("Joker Xue", null, alias("薛之谦")))
        assertNull(stationOriginalTitle("Joker Xue", "Joker Xue", null))
    }

    @Test fun `one lazy scope can display several independent items`() {
        val registry = AppleBrowseScopeRegistry()
        val scope = Any()
        registry.record("10", scope, alias("First"))
        registry.record("20", scope, alias("Second"))
        assertEquals(listOf(scope), registry.changed("10", alias("第一")))
        assertEquals(listOf(scope), registry.changed("20", alias("第二")))
        assertTrue(registry.changed("30", alias("第三")).isEmpty())
    }

    @Test fun `same entity on two pages updates both consumers exactly once`() {
        val registry = AppleBrowseScopeRegistry()
        val home = Any()
        val radio = Any()
        registry.record("10", home, null)
        registry.record("10", home, null)
        registry.record("10", radio, null)
        assertEquals(listOf(home, radio), registry.changed("10", alias("薛之谦")))
        assertTrue(registry.changed("10", alias("薛之谦")).isEmpty())
    }

    @Test fun `switching entities keeps each item's source availability independent`() {
        val registry = AppleBrowseScopeRegistry()
        val first = Any()
        val second = Any()
        registry.record("song:10", first, alias("原名"))
        registry.record("song:20", second, null)
        assertTrue(registry.changed("song:10", alias("原名")).isEmpty())
        assertEquals(listOf(second), registry.changed("song:20", alias("后到原名")))
    }

    @Test fun `configuration reset invalidates consumers and discards old source decisions`() {
        val registry = AppleBrowseScopeRegistry()
        val card = Any()
        registry.record("10", card, alias("原名"))
        registry.record("20", card, alias("地区名"))
        assertEquals(listOf(card), registry.clear())
        assertTrue(registry.changed("10", alias("迟到旧结果")).isEmpty())
        registry.record("10", card, null)
        assertEquals(listOf(card), registry.changed("10", alias("新配置结果")))
    }

    @Test fun `scope registry bounds retained identities`() {
        val registry = AppleBrowseScopeRegistry(2)
        val first = Any(); val second = Any(); val third = Any()
        registry.record("10", first, null)
        registry.record("20", second, null)
        registry.record("30", third, null)
        assertTrue(registry.changed("10", alias("old")).isEmpty())
        assertEquals(listOf(third), registry.changed("30", alias("new")))
    }

    @Test fun `recycled or shifted search model must not be notified using an old position`() {
        data class Model(val id: String)
        val previous = Model("10")
        assertTrue(isCurrentBrowseRow(previous, previous))
        assertFalse(isCurrentBrowseRow(previous, Model("10")))
        assertFalse(isCurrentBrowseRow(previous, Model("20")))
        assertFalse(isCurrentBrowseRow(null, null))
    }

    @Test fun `700 renderer profiles use original DEX names and descriptors only`() {
        val version = AppleMusicVersion("7.0.0-beta", 1606L)
        val renderers = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.BROWSE_COMPOSE_ITEM)
        assertEquals(setOf("Yb.f", "O9.j", "oa.i", "oa.s", "Yb.n"), renderers.map { it.className }.toSet())
        renderers.forEach {
            assertEquals("a", it.methodName)
            assertEquals(listOf("O0.j", "int", "java.util.List", "W8.d", "boolean", "java.lang.String", "pi.q", "pi.p", "boolean", "z0.m", "int"), it.parameterTypeNames)
            assertEquals(false, it.isStatic)
            assertEquals("void", it.returnTypeName)
        }
        val scope = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.BROWSE_COMPOSER_SCOPE).single()
        assertEquals("z0.m", scope.className); assertEquals("y", scope.methodName); assertEquals("z0.R0", scope.returnTypeName)
        val notify = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.RECYCLER_NOTIFY_ITEM_CHANGED).single()
        assertEquals("androidx.recyclerview.widget.RecyclerView\$f", notify.className)
        assertEquals("h", notify.methodName); assertEquals(listOf("int"), notify.parameterTypeNames)
    }

    @Test fun `isolated station search retains exact native callback and constructor member types`() {
        val version = AppleMusicVersion("7.0.0-beta", 1606L)
        val session = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.RADIO_SEARCH_SESSION).single()
        assertEquals("com.apple.android.music.mediaapi.repository.MediaApiSearchSessionImpl", session.className)
        assertEquals("Oj.F", session.runtimeMemberName(AppleMusicRuntimeMember.RADIO_SEARCH_SCOPE_CLASS))
        assertEquals("w9.a", session.runtimeMemberName(AppleMusicRuntimeMember.RADIO_SEARCH_MEDIA_API_CLASS))
        assertEquals("getCoroutineContext", session.runtimeMemberName(AppleMusicRuntimeMember.RADIO_SEARCH_SCOPE_CONTEXT_METHOD))
        val result = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.RADIO_SEARCH_RESULT).single()
        assertEquals("postSearchCatalogueResults", result.methodName)
        assertEquals(listOf("com.apple.android.music.mediaapi.repository.MediaApiSearchResultsResponse", "z9.f", "com.apple.android.music.mediaapi.repository.MediaApiRepository\$CATALOGUE_TYPE", "com.apple.android.music.mediaapi.repository.MediaApiRepository\$SearchSessionType"), result.parameterTypeNames)
    }

    @Test fun `700 browse and search profiles do not claim compatibility with older or unverified beta builds`() {
        listOf(AppleMusicVersion("6.5.3", 1599L), AppleMusicVersion("7.0.0-beta", 1608L)).forEach { version ->
            listOf(AppleMusicHookPoint.BROWSE_COMPOSE_ITEM, AppleMusicHookPoint.RADIO_SEARCH_SESSION, AppleMusicHookPoint.SEARCH_RESULTS_MODEL_BOUND).forEach { point ->
                assertTrue(AppleMusicHookProfiles.exactTargets(version, point).isEmpty())
            }
        }
    }

    private class TestApplication : Application() {
        lateinit var testClassLoader: ClassLoader
        override fun getClassLoader(): ClassLoader = testClassLoader
    }

    private class RecordingHost : OfficialProviderHost {
        override val packageName = "com.apple.android.music"
        override val processName = "com.apple.android.music"
        val intercepted = mutableListOf<Pair<Executable, OfficialProviderInterceptor>>()

        override fun hookApplication(callback: OfficialProviderApplicationCallback) = Unit
        override fun hookMediaSession(
            playbackStateCallback: OfficialProviderPlaybackStateCallback,
            metadataCallback: OfficialProviderMetadataCallback,
        ) = Unit
        override fun hookAfterMethod(
            target: OfficialProviderMethodTarget,
            callback: OfficialProviderMethodCallback,
        ) = Unit
        override fun hookMethodResult(
            target: OfficialProviderMethodTarget,
            callback: OfficialProviderMethodResultCallback,
        ) = Unit
        override fun hookAfterConstructor(
            target: OfficialProviderConstructorTarget,
            callback: OfficialProviderConstructorCallback,
        ) = Unit
        override fun hookAfterDexMethod(
            application: Application,
            query: OfficialProviderDexMethodQuery,
            callback: OfficialProviderMethodCallback,
        ) = Unit
        override fun resolveDexMethods(
            application: Application,
            queries: List<OfficialProviderDexMethodQuery>,
            callback: OfficialProviderDexMethodsCallback,
        ) = Unit

        override fun intercept(
            executable: Executable,
            interceptor: OfficialProviderInterceptor,
        ): OfficialProviderHookHandle {
            intercepted += executable to interceptor
            return OfficialProviderHookHandle {}
        }
    }

    private class HomeBindingFixture(version: AppleMusicVersion) : AutoCloseable {
        private val tempDir: File = Files.createTempDirectory("browse-home-test-").toFile()
        val fixtureClassLoader: URLClassLoader
        val host = RecordingHost()
        val runtime: AppleMusicProviderRuntime
        val bindings: AppleDataBindingMetadataHooks
        val catalog: AppleInternalCatalogResolver
        val browse: AppleBrowseMetadataHooks
        val queuedMain = ArrayDeque<Runnable>()
        val delayedCallbacks = mutableListOf<Runnable>()
        val batchQueries = mutableListOf<List<String>>()
        val pendingResponders = ArrayDeque<(Map<String, Pair<String, String?>>?) -> Unit>()

        init {
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
            val listenerClassTemplate = { suffix: String ->
                """
                package com.apple.android.music.listennow;
                import com.apple.android.music.mediaapi.models.MediaEntity;
                public class ListenNowEpoxyController${'$'}$suffix {
                    public MediaEntity entity;
                    public ListenNowEpoxyController${'$'}$suffix(MediaEntity entity) { this.entity = entity; }
                    public void onModelBound(Object model, Object holder, int position) {}
                }
                """.trimIndent()
            }
            val sources = mapOf(
                "com/apple/android/music/mediaapi/models/internals/Attributes.java" to """
                    package com.apple.android.music.mediaapi.models.internals;
                    public class Attributes {
                        private final String name;
                        private final String curatorName;
                        public Attributes(String name, String curatorName) {
                            this.name = name;
                            this.curatorName = curatorName;
                        }
                        public String getName() { return name; }
                        public String getCuratorName() { return curatorName; }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/models/MediaEntity.java" to """
                    package com.apple.android.music.mediaapi.models;
                    import com.apple.android.music.mediaapi.models.internals.Attributes;
                    public class MediaEntity {
                        private final String id;
                        private final Attributes attributes;
                        public MediaEntity(String id, Attributes attributes) {
                            this.id = id;
                            this.attributes = attributes;
                        }
                        public String getId() { return id; }
                        public String catalogId() { return id; }
                        public String getTitle() { return attributes != null ? attributes.getName() : null; }
                        public Attributes getAttributes() { return attributes; }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/models/RadioStation.java" to """
                    package com.apple.android.music.mediaapi.models;
                    import com.apple.android.music.mediaapi.models.internals.Attributes;
                    public class RadioStation extends MediaEntity {
                        public RadioStation(String id, Attributes attributes) { super(id, attributes); }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/models/Playlist.java" to """
                    package com.apple.android.music.mediaapi.models;
                    import com.apple.android.music.mediaapi.models.internals.Attributes;
                    public class Playlist extends MediaEntity {
                        public Playlist(String id, Attributes attributes) { super(id, attributes); }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/repository/MediaApiRepositoryHolder.java" to """
                    package com.apple.android.music.mediaapi.repository;
                    public class MediaApiRepositoryHolder {}
                """.trimIndent(),
                "androidx/databinding/d.java" to "package androidx.databinding; public interface d {}",
                "androidx/databinding/ViewDataBinding.java" to """
                    package androidx.databinding;
                    import android.view.View;
                    import java.util.LinkedHashMap;
                    import java.util.Map;
                    public class ViewDataBinding {
                        public boolean supportsTitle = true;
                        public boolean supportsSubtitle = true;
                        public int executedCount = 0;
                        public final Map<Integer, Object> variables = new LinkedHashMap<>();
                        public ViewDataBinding(Object obj, View root, int localFieldCount) {}
                        public void o0(int id, d observable) {}
                        public void w() {}
                        public void n() { executedCount++; }
                        public boolean l0(int id, Object value) {
                            if (id == 1 && !supportsTitle) return false;
                            if (id == 2 && !supportsSubtitle) return false;
                            variables.put(id, value);
                            return true;
                        }
                    }
                """.trimIndent(),
                "com/apple/android/music/playback/BR.java" to """
                    package com.apple.android.music.playback;
                    public class BR {
                        public static final int title = 1;
                        public static final int subtitle = 2;
                    }
                """.trimIndent(),
                "androidx/recyclerview/widget/RecyclerView.java" to "package androidx.recyclerview.widget; public class RecyclerView {}",
                "com/apple/android/music/model/BaseContentItem.java" to "package com.apple.android.music.model; public class BaseContentItem {}",
                "com/apple/android/music/listennow/ListenNowEpoxyController\$r0.java" to """
                    package com.apple.android.music.listennow;
                    public class ListenNowEpoxyController${'$'}r0 {}
                """.trimIndent(),
                "xvk.java" to """
                    import com.apple.android.music.listennow.ListenNowEpoxyController${'$'}r0;
                    public class xvk {
                        public ListenNowEpoxyController${'$'}r0 l = new ListenNowEpoxyController${'$'}r0();
                        public String R;
                        public String S;
                        public xvk(String r, String s) { R = r; S = s; }
                    }
                """.trimIndent(),
                "kgg.java" to "public class kgg { public String T; public String U; public kgg(String t, String u) { T = t; U = u; } }",
                "lgg.java" to "public class lgg { public String P; public String Q; public lgg(String p, String q) { P = p; Q = q; } }",
                "wvk.java" to "public class wvk { public String P; public String Q; public wvk(String p, String q) { P = p; Q = q; } }",
                "zvk.java" to "public class zvk { public String P; public String Q; public zvk(String p, String q) { P = p; Q = q; } }",
                "eqk.java" to "public class eqk { public String L; public eqk(String l) { L = l; } }",
                "com/apple/android/music/listennow/ListenNowEpoxyController\$q0.java" to listenerClassTemplate("q0"),
                "com/apple/android/music/listennow/ListenNowEpoxyController\$y.java" to listenerClassTemplate("y"),
                "com/apple/android/music/listennow/ListenNowEpoxyController\$c0.java" to listenerClassTemplate("c0"),
                "com/apple/android/music/listennow/ListenNowEpoxyController\$m.java" to listenerClassTemplate("m"),
                "com/apple/android/music/listennow/ListenNowEpoxyController\$n0.java" to listenerClassTemplate("n0"),
                "com/apple/android/music/listennow/ListenNowEpoxyController\$x0.java" to listenerClassTemplate("x0"),
            )
            val files = sources.map { (path, content) ->
                File(tempDir, path).apply {
                    parentFile?.mkdirs()
                    writeText(content)
                }
            }
            compiler.getStandardFileManager(null, null, null).use { fm ->
                val ok = compiler.getTask(
                    null,
                    fm,
                    null,
                    listOf("-d", tempDir.absolutePath),
                    null,
                    fm.getJavaFileObjectsFromFiles(files),
                ).call()
                check(ok) { "Failed to compile fake ListenNow classes" }
            }
            fixtureClassLoader = URLClassLoader(
                arrayOf(tempDir.toURI().toURL()),
                AppleBrowseMetadataTest::class.java.classLoader,
            )
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
                isAccessible = true
                get(null) as Unsafe
            }
            val app = (unsafe.allocateInstance(TestApplication::class.java) as TestApplication).apply {
                testClassLoader = fixtureClassLoader
            }
            val resolver = AppleMusicHookResolver(version, fixtureClassLoader)
            runtime = AppleMusicProviderRuntime(host, fixtureClassLoader).apply { attach(app, resolver) }
            val bindingHost = Proxy.newProxyInstance(
                AppleDataBindingMetadataHost::class.java.classLoader,
                arrayOf(AppleDataBindingMetadataHost::class.java),
            ) { _, method, _ ->
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Long.TYPE -> 0L
                    List::class.java -> emptyList<Any>()
                    InAppOriginalResolutionMode::class.java -> InAppOriginalResolutionMode.AFTER_LOCALIZED
                    else -> null
                }
            } as AppleDataBindingMetadataHost
            bindings = AppleDataBindingMetadataHooks(runtime, bindingHost).apply {
                installDataBindingHooks()
            }
            catalog = (unsafe.allocateInstance(AppleInternalCatalogResolver::class.java) as AppleInternalCatalogResolver).apply {
                contentUiLanguageSelection = AppleMusicPreferenceKeys.APPLE_MUSIC_CONTENT_UI_LANGUAGE_NONE
            }
            val metadataStore = AppleMetadataOverrideStore()
            val attrNameMethod = fixtureClassLoader
                .loadClass("com.apple.android.music.mediaapi.models.internals.Attributes")
                .getMethod("getName")
            val entityAttrsMethod = fixtureClassLoader
                .loadClass("com.apple.android.music.mediaapi.models.MediaEntity")
                .getMethod("getAttributes")
            val surfaceHost = Proxy.newProxyInstance(
                AppleArtistSurfaceHost::class.java.classLoader,
                arrayOf(AppleArtistSurfaceHost::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "mediaApiEntityAttributes" -> entityAttrsMethod.invoke(args[0])
                    "mediaApiAttribute" -> {
                        if (args[1] == AppleMediaApiTextAttribute.NAME) attrNameMethod.invoke(args[0]) else null
                    }
                    "knownArtistProfileCredits" -> emptySet<String>()
                    "shouldRequestOverride" -> false
                    "nextMetadataTraceSequence" -> 1L
                    else -> null
                }
            } as AppleArtistSurfaceHost
            browse = AppleBrowseMetadataHooks(
                runtime = runtime,
                host = surfaceHost,
                bindings = bindings,
                metadataStore = metadataStore,
                catalog = catalog,
                originalEnabled = { false },
                nowMs = { 1_000L },
                postMain = { runnable -> queuedMain += runnable },
                postMainDelayed = { runnable, _ -> delayedCallbacks += runnable },
                removeMainCallbacks = { runnable -> delayedCallbacks.remove(runnable) },
                queryPlaylists = { _, _, ids, onResult ->
                    batchQueries += ids
                    pendingResponders += onResult
                },
            ).apply { install() }
        }

        fun hookedMethodNamesByClass(): Map<String, List<String>> =
            host.intercepted
                .mapNotNull { (exec, _) -> exec as? Method }
                .groupBy({ it.declaringClass.name }, { it.name })

        fun newAttributes(name: String, curator: String?): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes")
                .getConstructor(String::class.java, String::class.java)
                .newInstance(name, curator)

        fun newStation(id: String, name: String): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.RadioStation")
                .getConstructor(String::class.java, fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes"))
                .newInstance(id, newAttributes(name, null))

        fun newPlaylist(id: String, name: String, curator: String?): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.Playlist")
                .getConstructor(String::class.java, fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes"))
                .newInstance(id, newAttributes(name, curator))

        fun newBinding(supportsTitle: Boolean = true, supportsSubtitle: Boolean = true): Any {
            val clazz = fixtureClassLoader.loadClass("androidx.databinding.ViewDataBinding")
            return clazz.getConstructor(
                Any::class.java,
                android.view.View::class.java,
                Int::class.javaPrimitiveType,
            ).newInstance(null, null, 0).also { binding ->
                clazz.getField("supportsTitle").setBoolean(binding, supportsTitle)
                clazz.getField("supportsSubtitle").setBoolean(binding, supportsSubtitle)
            }
        }

        fun newListener(suffix: String, entity: Any): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.listennow.ListenNowEpoxyController\$$suffix")
                .getConstructor(fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.MediaEntity"))
                .newInstance(entity)

        fun newModel(name: String, arg1: String, arg2: String? = null): Any {
            val clazz = fixtureClassLoader.loadClass(name)
            return if (arg2 == null) {
                clazz.getConstructor(String::class.java).newInstance(arg1)
            } else {
                clazz.getConstructor(String::class.java, String::class.java).newInstance(arg1, arg2)
            }
        }

        fun invokeOnModelBound(suffix: String, listener: Any, model: Any, binding: Any) {
            val ownerName = "com.apple.android.music.listennow.ListenNowEpoxyController\$$suffix"
            val hook = host.intercepted.single { (exec, _) ->
                exec is Method && exec.declaringClass.name == ownerName && exec.name == "onModelBound"
            }
            val call = Proxy.newProxyInstance(
                OfficialProviderCall::class.java.classLoader,
                arrayOf(OfficialProviderCall::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getExecutable" -> hook.first
                    "getThisObject" -> listener
                    "getArgs" -> listOf(model, binding, 0)
                    "proceed", "proceedWith" -> null
                    "toString" -> "FakeOnModelBoundCall"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> args?.firstOrNull() === this
                    else -> null
                }
            } as OfficialProviderCall
            hook.second.intercept(call)
        }

        fun bindingVars(binding: Any): Map<Int, Any?> {
            @Suppress("UNCHECKED_CAST")
            return fixtureClassLoader.loadClass("androidx.databinding.ViewDataBinding")
                .getField("variables").get(binding) as Map<Int, Any?>
        }

        fun drainMain() {
            while (queuedMain.isNotEmpty()) {
                queuedMain.removeFirst().run()
            }
        }

        fun flushDelayed() {
            val pending = delayedCallbacks.toList()
            delayedCallbacks.clear()
            pending.forEach(Runnable::run)
        }

        override fun close() {
            runCatching { fixtureClassLoader.close() }
            tempDir.deleteRecursively()
        }
    }

    @Test fun `1631 installs standard and five extra home listeners and routes radio and playlist bindings`() {
        HomeBindingFixture(AppleMusicVersion("7.1.0-beta", 1631L)).use { fx ->
            val hooked = fx.hookedMethodNamesByClass()
            val expectedListeners = listOf(
                "com.apple.android.music.listennow.ListenNowEpoxyController\$q0",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$y",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$c0",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$m",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$n0",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$x0",
            )
            expectedListeners.forEach { owner ->
                assertEquals(listOf("onModelBound"), hooked[owner])
            }

            // Extra listener $y routes RadioStation to radio.bind.
            val station = fx.newStation("ra.dt", "Featuring David Tao")
            val stationBinding = fx.newBinding()
            fx.invokeOnModelBound("y", fx.newListener("y", station), fx.newModel("kgg", "Featuring David Tao", "Radio Station"), stationBinding)
            fx.drainMain()
            assertEquals("Featuring David Tao", fx.bindingVars(stationBinding)[1])
            assertFalse(fx.bindingVars(stationBinding).containsKey(2))

            // Extra listeners route Playlist to playlists.bind with safe model subtitle handling.
            fx.catalog.contentUiLanguageSelection = AppleMusicPreferenceKeys.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_US
            val curatorPlaylist = fx.newPlaylist("pl.cpop", "Mandopop Hits", "Apple Music Mandopop")
            val madeForYouPlaylist = fx.newPlaylist("pl.pm-mix", "Heavy Rotation Mix", "Apple Music")
            val concertPlaylist = fx.newPlaylist("pl.concert", "Tour Live", "Apple Music Live")
            val standardPlaylist = fx.newPlaylist("pl.std", "Today's Hits", "Apple Music Hits")
            val superHeroPlaylist = fx.newPlaylist("pl.hero", "Super Hero", "Apple Music")

            val curatorBinding = fx.newBinding()
            val madeForYouBinding = fx.newBinding()
            val zvkBinding = fx.newBinding()
            val xvkBinding = fx.newBinding()
            val eqkBinding = fx.newBinding(supportsTitle = false, supportsSubtitle = false)

            fx.invokeOnModelBound("c0", fx.newListener("c0", curatorPlaylist), fx.newModel("lgg", "Mandopop Hits", "Apple Music Mandopop"), curatorBinding)
            fx.invokeOnModelBound("m", fx.newListener("m", madeForYouPlaylist), fx.newModel("wvk", "Heavy Rotation Mix", "Made for You"), madeForYouBinding)
            fx.invokeOnModelBound("n0", fx.newListener("n0", concertPlaylist), fx.newModel("zvk", "Tour Live", "Apple Music Live"), zvkBinding)
            fx.invokeOnModelBound("q0", fx.newListener("q0", standardPlaylist), fx.newModel("xvk", "Today's Hits", "Apple Music Hits"), xvkBinding)
            fx.invokeOnModelBound("x0", fx.newListener("x0", superHeroPlaylist), fx.newModel("eqk", "Super Hero"), eqkBinding)

            fx.flushDelayed()
            assertEquals(1, fx.batchQueries.size)
            assertEquals(listOf("pl.cpop", "pl.pm-mix", "pl.concert", "pl.std", "pl.hero"), fx.batchQueries[0])

            fx.pendingResponders.removeFirst().invoke(
                mapOf(
                    "pl.cpop" to ("华语流行金曲" to "Apple Music 华语流行"),
                    "pl.pm-mix" to ("高频播放精选" to "Apple Music"),
                    "pl.concert" to ("巡演现场" to "Apple Music 现场"),
                    "pl.std" to ("今日热门" to "Apple Music 热门"),
                    "pl.hero" to ("超级英雄" to "Apple Music"),
                ),
            )
            fx.drainMain()

            assertEquals("华语流行金曲", fx.bindingVars(curatorBinding)[1])
            assertEquals("Apple Music 华语流行", fx.bindingVars(curatorBinding)[2])
            assertEquals("高频播放精选", fx.bindingVars(madeForYouBinding)[1])
            assertFalse(fx.bindingVars(madeForYouBinding).containsKey(2))
            assertEquals("巡演现场", fx.bindingVars(zvkBinding)[1])
            assertEquals("Apple Music 现场", fx.bindingVars(zvkBinding)[2])
            assertEquals("今日热门", fx.bindingVars(xvkBinding)[1])
            assertEquals("Apple Music 热门", fx.bindingVars(xvkBinding)[2])
            assertTrue(fx.bindingVars(eqkBinding).isEmpty())
        }
    }

    @Test fun `1629 installs only standard home listener and skips extra listeners`() {
        HomeBindingFixture(AppleMusicVersion("7.1.0-beta", 1629L)).use { fx ->
            val hooked = fx.hookedMethodNamesByClass()
            assertEquals(
                listOf("onModelBound"),
                hooked["com.apple.android.music.listennow.ListenNowEpoxyController\$q0"],
            )
            listOf("\$y", "\$c0", "\$m", "\$n0", "\$x0").forEach { suffix ->
                assertNull(hooked["com.apple.android.music.listennow.ListenNowEpoxyController$suffix"])
            }
        }
    }
}
