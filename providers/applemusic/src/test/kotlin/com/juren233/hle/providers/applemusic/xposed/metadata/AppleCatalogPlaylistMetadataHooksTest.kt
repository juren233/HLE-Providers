/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class AppleCatalogPlaylistMetadataHooksTest {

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

    private class PlaylistFixture(
        transform: (String) -> String = { it },
    ) : AutoCloseable {
        private val tempDir: File = Files.createTempDirectory("playlist-hooks-test-").toFile()
        val fixtureClassLoader: URLClassLoader
        val host = RecordingHost()
        val runtime: AppleMusicProviderRuntime
        val bindings: AppleDataBindingMetadataHooks
        val catalog: AppleInternalCatalogResolver
        val surfaceHost: AppleArtistSurfaceHost
        val hooks: AppleCatalogPlaylistMetadataHooks
        val invalidations = mutableListOf<Pair<String, String>>()
        val queuedMain = ArrayDeque<Runnable>()
        val delayedCallbacks = mutableListOf<Runnable>()
        val batchQueries = mutableListOf<Triple<String, String, List<String>>>()
        val pendingResponders = ArrayDeque<(Map<String, Pair<String, String?>>?) -> Unit>()
        var currentTimeMs = 1_000L

        init {
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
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
                        private final String catalogIdValue;
                        private final Attributes attributes;
                        public MediaEntity(String id, String catalogIdValue, Attributes attributes) {
                            this.id = id;
                            this.catalogIdValue = catalogIdValue;
                            this.attributes = attributes;
                        }
                        public String getId() { return id; }
                        public String catalogId() { return catalogIdValue; }
                        public String getTitle() { return attributes != null ? attributes.getName() : null; }
                        public Attributes getAttributes() { return attributes; }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/models/Playlist.java" to """
                    package com.apple.android.music.mediaapi.models;
                    import com.apple.android.music.mediaapi.models.internals.Attributes;
                    public class Playlist extends MediaEntity {
                        public Playlist(String id, Attributes attributes) {
                            super(id, id, attributes);
                        }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/models/LibraryPlaylist.java" to """
                    package com.apple.android.music.mediaapi.models;
                    import com.apple.android.music.mediaapi.models.internals.Attributes;
                    public class LibraryPlaylist extends Playlist {
                        private final String globalId;
                        public LibraryPlaylist(String id, String globalId, Attributes attributes) {
                            super(id, attributes);
                            this.globalId = globalId;
                        }
                        @Override
                        public String catalogId() { return globalId; }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/models/RadioStation.java" to """
                    package com.apple.android.music.mediaapi.models;
                    import com.apple.android.music.mediaapi.models.internals.Attributes;
                    public class RadioStation extends MediaEntity {
                        public RadioStation(String id, Attributes attributes) {
                            super(id, id, attributes);
                        }
                    }
                """.trimIndent(),
                "com/apple/android/music/mediaapi/repository/MediaApiRepositoryHolder.java" to """
                    package com.apple.android.music.mediaapi.repository;
                    public class MediaApiRepositoryHolder {}
                """.trimIndent(),
                "androidx/databinding/d.java" to """
                    package androidx.databinding;
                    public interface d {}
                """.trimIndent(),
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
                "androidx/recyclerview/widget/RecyclerView.java" to """
                    package androidx.recyclerview.widget;
                    public class RecyclerView {}
                """.trimIndent(),
                "com/apple/android/music/model/BaseContentItem.java" to """
                    package com.apple.android.music.model;
                    public class BaseContentItem {}
                """.trimIndent(),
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
                check(ok) { "Failed to compile fake playlist classes" }
            }
            fixtureClassLoader = URLClassLoader(
                arrayOf(tempDir.toURI().toURL()),
                AppleCatalogPlaylistMetadataHooksTest::class.java.classLoader,
            )
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
                isAccessible = true
                get(null) as Unsafe
            }
            val app = (unsafe.allocateInstance(TestApplication::class.java) as TestApplication).apply {
                testClassLoader = fixtureClassLoader
            }
            val resolver = AppleMusicHookResolver(AppleMusicVersion("7.1.0-beta", 1631L), fixtureClassLoader)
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
                contentUiLanguageSelection = AppleMusicPreferenceKeys.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_US
            }
            val attrNameMethod = fixtureClassLoader
                .loadClass("com.apple.android.music.mediaapi.models.internals.Attributes")
                .getMethod("getName")
            val entityAttrsMethod = fixtureClassLoader
                .loadClass("com.apple.android.music.mediaapi.models.MediaEntity")
                .getMethod("getAttributes")
            surfaceHost = Proxy.newProxyInstance(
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
            hooks = AppleCatalogPlaylistMetadataHooks(
                runtime = runtime,
                host = surfaceHost,
                bindings = bindings,
                catalog = catalog,
                invalidate = { key, title -> invalidations += key to title },
                nowMs = { currentTimeMs },
                postMain = { runnable -> queuedMain += runnable },
                postMainDelayed = { runnable, _ -> delayedCallbacks += runnable },
                removeMainCallbacks = { runnable -> delayedCallbacks.remove(runnable) },
                transformText = transform,
                queryPlaylists = { storefront, language, ids, onResult ->
                    batchQueries += Triple(storefront, language, ids)
                    pendingResponders += onResult
                },
            ).apply { install() }
        }

        fun newAttributes(name: String, curator: String?): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes")
                .getConstructor(String::class.java, String::class.java)
                .newInstance(name, curator)

        fun newPlaylist(id: String, name: String, curator: String? = null): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.Playlist")
                .getConstructor(String::class.java, fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes"))
                .newInstance(id, newAttributes(name, curator))

        fun newLibraryPlaylist(id: String, globalId: String?, name: String, curator: String? = null): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.LibraryPlaylist")
                .getConstructor(String::class.java, String::class.java, fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes"))
                .newInstance(id, globalId, newAttributes(name, curator))

        fun newStation(id: String, name: String): Any =
            fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.RadioStation")
                .getConstructor(String::class.java, fixtureClassLoader.loadClass("com.apple.android.music.mediaapi.models.internals.Attributes"))
                .newInstance(id, newAttributes(name, null))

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

        fun bindingVars(binding: Any): Map<Int, Any?> {
            @Suppress("UNCHECKED_CAST")
            return fixtureClassLoader.loadClass("androidx.databinding.ViewDataBinding")
                .getField("variables").get(binding) as Map<Int, Any?>
        }

        fun executedCount(binding: Any): Int =
            fixtureClassLoader.loadClass("androidx.databinding.ViewDataBinding")
                .getField("executedCount").getInt(binding)

        fun flushDelayed() {
            val pending = delayedCallbacks.toList()
            delayedCallbacks.clear()
            pending.forEach(Runnable::run)
        }

        fun drainMain() {
            while (queuedMain.isNotEmpty()) {
                queuedMain.removeFirst().run()
            }
        }

        fun invokeEntityGetTitle(entity: Any): String? {
            val method = fixtureClassLoader
                .loadClass("com.apple.android.music.mediaapi.models.MediaEntity")
                .getMethod("getTitle")
            val hook = host.intercepted.last { (exec, _) -> exec is Method && exec.name == "getTitle" }
            val call = Proxy.newProxyInstance(
                OfficialProviderCall::class.java.classLoader,
                arrayOf(OfficialProviderCall::class.java),
            ) { _, m, args ->
                when (m.name) {
                    "getExecutable" -> hook.first
                    "getThisObject" -> entity
                    "getArgs" -> emptyList<Any?>()
                    "proceed" -> method.invoke(entity)
                    "proceedWith" -> method.invoke(entity)
                    "toString" -> "FakeGetTitleCall"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> args?.firstOrNull() === this
                    else -> null
                }
            } as OfficialProviderCall
            return hook.second.intercept(call) as? String
        }

        override fun close() {
            runCatching { fixtureClassLoader.close() }
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `extractCatalogPlaylistId handles catalog personal mix library and invalid ids`() {
        assertEquals("pl.12345", extractCatalogPlaylistId("pl.12345", null))
        assertEquals("pl.pm-29b2abc", extractCatalogPlaylistId(null, " pl.pm-29b2abc "))
        assertEquals("pl.u-8a9b", extractCatalogPlaylistId("pl.u-8a9b", "p.1"))
        assertEquals("pl.abc", extractCatalogPlaylistId("pl.abc", "p.1"))
        assertNull(extractCatalogPlaylistId(null, "p.1"))
        assertNull(extractCatalogPlaylistId("", "p.1"))
        assertNull(extractCatalogPlaylistId("pl.", "pl. "))
        assertNull(extractCatalogPlaylistId("pl.a,b", "pl.a&b"))
        assertNull(extractCatalogPlaylistId("pl.a?x=1", "pl.a/b#c"))
    }

    @Test
    fun `shouldLocalizePlaylistSubtitle only allows exact curator match`() {
        assertTrue(shouldLocalizePlaylistSubtitle("Apple Music Mandopop", "Apple Music Mandopop"))
        assertTrue(shouldLocalizePlaylistSubtitle(" Apple Music Mandopop ", "Apple Music Mandopop"))
        assertFalse(shouldLocalizePlaylistSubtitle("Made for You", "Apple Music Mandopop"))
        assertFalse(shouldLocalizePlaylistSubtitle("歌单", "Apple Music Mandopop"))
        assertFalse(shouldLocalizePlaylistSubtitle("周杰伦, 林俊杰", "Apple Music Mandopop"))
        assertFalse(shouldLocalizePlaylistSubtitle("", "Apple Music Mandopop"))
        assertFalse(shouldLocalizePlaylistSubtitle("Apple Music Mandopop", null))
        assertFalse(shouldLocalizePlaylistSubtitle(null, null))
    }

    @Test
    fun `debounce merges playlists into single batch and splits over twenty`() {
        PlaylistFixture().use { fx ->
            val entities = (1..25).map { idx -> fx.newPlaylist("pl.list$idx", "Playlist $idx") }
            entities.forEach { assertEquals("Playlist ${entities.indexOf(it) + 1}", fx.hooks.observe(it)?.let { k -> fx.hooks.display(k) }) }
            assertEquals(1, fx.delayedCallbacks.size)
            assertEquals(0, fx.batchQueries.size)

            fx.flushDelayed()
            assertEquals(1, fx.batchQueries.size)
            assertEquals("us", fx.batchQueries[0].first)
            assertEquals("zh-Hans-CN", fx.batchQueries[0].second)
            assertEquals(20, fx.batchQueries[0].third.size)
            assertEquals("pl.list1", fx.batchQueries[0].third.first())
            assertEquals("pl.list20", fx.batchQueries[0].third.last())

            fx.pendingResponders.removeFirst().invoke(emptyMap())
            fx.drainMain()
            assertEquals(1, fx.delayedCallbacks.size)

            fx.flushDelayed()
            assertEquals(2, fx.batchQueries.size)
            assertEquals(5, fx.batchQueries[1].third.size)
            assertEquals((21..25).map { "pl.list$it" }, fx.batchQueries[1].third)
        }
    }

    @Test
    fun `localization updates entity title and safe subtitle while skipping eqk without title`() {
        PlaylistFixture().use { fx ->
            val curatorMatch = fx.newLibraryPlaylist("p.1", "pl.mandopop", "Mandopop Hits", "Apple Music Mandopop")
            val madeForYou = fx.newPlaylist("pl.pm-heavy", "Heavy Rotation Mix", "Apple Music")
            val eqkCard = fx.newPlaylist("pl.super", "Super Hero", "Apple Music")

            val bindingCurator = fx.newBinding(supportsTitle = true, supportsSubtitle = true)
            val bindingMadeForYou = fx.newBinding(supportsTitle = true, supportsSubtitle = true)
            val bindingEqk = fx.newBinding(supportsTitle = false, supportsSubtitle = false)

            fx.hooks.bind(curatorMatch, bindingCurator, boundSubtitle = "Apple Music Mandopop")
            fx.hooks.bind(madeForYou, bindingMadeForYou, boundSubtitle = "Made for You")
            fx.hooks.bind(eqkCard, bindingEqk, boundSubtitle = null)
            assertEquals("Mandopop Hits", fx.invokeEntityGetTitle(curatorMatch))

            fx.flushDelayed()
            fx.pendingResponders.removeFirst().invoke(
                mapOf(
                    "pl.mandopop" to ("华语流行金曲" to "Apple Music 华语流行"),
                    "pl.pm-heavy" to ("高频播放精选" to "Apple Music"),
                    "pl.super" to ("超级英雄" to "Apple Music"),
                ),
            )
            fx.drainMain()

            assertEquals("华语流行金曲", fx.invokeEntityGetTitle(curatorMatch))
            assertEquals("华语流行金曲", fx.hooks.display("playlist:pl.mandopop"))
            assertEquals("华语流行金曲", fx.bindingVars(bindingCurator)[1])
            assertEquals("Apple Music 华语流行", fx.bindingVars(bindingCurator)[2])
            assertEquals(1, fx.executedCount(bindingCurator))

            assertEquals("高频播放精选", fx.bindingVars(bindingMadeForYou)[1])
            assertFalse(fx.bindingVars(bindingMadeForYou).containsKey(2))
            assertEquals(1, fx.executedCount(bindingMadeForYou))

            assertTrue(fx.bindingVars(bindingEqk).isEmpty())
            assertEquals(0, fx.executedCount(bindingEqk))
        }
    }

    @Test
    fun `miss enforces sixty second retry cooldown before allowing next lookup`() {
        PlaylistFixture().use { fx ->
            val privateCatalogLike = fx.newPlaylist("pl.u-private", "My Mix")
            fx.hooks.observe(privateCatalogLike)
            fx.flushDelayed()
            assertEquals(1, fx.batchQueries.size)
            fx.pendingResponders.removeFirst().invoke(emptyMap())
            fx.drainMain()

            fx.currentTimeMs += 59_999L
            fx.hooks.observe(privateCatalogLike)
            assertTrue(fx.delayedCallbacks.isEmpty())
            assertEquals(1, fx.batchQueries.size)

            fx.currentTimeMs += 1L
            fx.hooks.observe(privateCatalogLike)
            assertEquals(1, fx.delayedCallbacks.size)
            fx.flushDelayed()
            assertEquals(2, fx.batchQueries.size)
        }
    }

    @Test
    fun `recycled binding ignores late response for previous playlist`() {
        PlaylistFixture().use { fx ->
            val playlistA = fx.newPlaylist("pl.a", "Playlist A", "Curator A")
            val station = fx.newStation("ra.1", "Radio A")
            val binding = fx.newBinding()

            fx.hooks.bind(playlistA, binding, boundSubtitle = "Curator A")
            fx.flushDelayed()
            fx.hooks.bind(station, binding, boundSubtitle = null)

            fx.pendingResponders.removeFirst().invoke(mapOf("pl.a" to ("歌单 A" to "策划 A")))
            fx.drainMain()

            assertTrue(fx.bindingVars(binding).isEmpty())
            assertEquals(0, fx.executedCount(binding))
        }
    }

    @Test
    fun `clear discards in-flight responses and restores native title and allowed curator`() {
        PlaylistFixture().use { fx ->
            val curatorPlaylist = fx.newPlaylist("pl.1", "Native One", "Native Curator")
            val madeForYouPlaylist = fx.newPlaylist("pl.2", "Native Two", "Apple Music")
            val pendingPlaylist = fx.newPlaylist("pl.3", "Pending Three")

            val bindingOne = fx.newBinding()
            val bindingTwo = fx.newBinding()

            fx.hooks.bind(curatorPlaylist, bindingOne, boundSubtitle = "Native Curator")
            fx.hooks.bind(madeForYouPlaylist, bindingTwo, boundSubtitle = "Made for You")
            fx.flushDelayed()
            fx.pendingResponders.removeFirst().invoke(
                mapOf(
                    "pl.1" to ("本地化一" to "本地策划"),
                    "pl.2" to ("本地化二" to "Apple Music"),
                ),
            )
            fx.drainMain()
            assertEquals("本地化一", fx.bindingVars(bindingOne)[1])
            assertEquals("本地策划", fx.bindingVars(bindingOne)[2])

            fx.hooks.observe(pendingPlaylist)
            fx.flushDelayed()
            val staleResponder = fx.pendingResponders.removeFirst()

            fx.hooks.clear()
            assertEquals("Native One", fx.bindingVars(bindingOne)[1])
            assertEquals("Native Curator", fx.bindingVars(bindingOne)[2])
            assertEquals("Native Two", fx.bindingVars(bindingTwo)[1])
            assertFalse(fx.bindingVars(bindingTwo).containsKey(2))

            staleResponder.invoke(mapOf("pl.3" to ("迟到标题" to "迟到策划")))
            fx.drainMain()
            assertNull(fx.hooks.display("playlist:pl.3"))
            assertEquals("Pending Three", fx.invokeEntityGetTitle(pendingPlaylist))
        }
    }

    @Test
    fun `transformText applies simplified conversion to playlist title and curator`() {
        PlaylistFixture(
            transform = { text ->
                text.replace("華語", "华语").replace("精選", "精选")
            },
        ).use { fx ->
            val playlist = fx.newPlaylist("pl.tw", "Mandopop", "Apple Music Mandopop")
            val binding = fx.newBinding()
            fx.hooks.bind(playlist, binding, boundSubtitle = "Apple Music Mandopop")
            fx.flushDelayed()
            fx.pendingResponders.removeFirst().invoke(
                mapOf("pl.tw" to ("華語流行精選" to "Apple Music 華語精選")),
            )
            fx.drainMain()

            assertEquals("华语流行精选", fx.hooks.display("playlist:pl.tw"))
            assertEquals("华语流行精选", fx.bindingVars(binding)[1])
            assertEquals("Apple Music 华语精选", fx.bindingVars(binding)[2])
        }
    }

    @Test
    fun `late curator backfill enables subtitle and disabled language clears all pending queued entries`() {
        PlaylistFixture().use { fx ->
            val withoutCurator = fx.newPlaylist("pl.backfill", "Mandopop", null)
            val withCurator = fx.newPlaylist("pl.backfill", "Mandopop", "Apple Music Mandopop")
            val binding = fx.newBinding()
            fx.hooks.observe(withoutCurator)
            fx.hooks.bind(withCurator, binding, boundSubtitle = "Apple Music Mandopop")
            fx.flushDelayed()
            fx.pendingResponders.removeFirst().invoke(
                mapOf("pl.backfill" to ("华语流行" to "Apple Music 华语流行")),
            )
            fx.drainMain()
            assertEquals("华语流行", fx.bindingVars(binding)[1])
            assertEquals("Apple Music 华语流行", fx.bindingVars(binding)[2])

            val extra = (1..25).map { idx -> fx.newPlaylist("pl.pending$idx", "List $idx") }
            extra.forEach { fx.hooks.observe(it) }
            fx.catalog.contentUiLanguageSelection = AppleMusicPreferenceKeys.APPLE_MUSIC_CONTENT_UI_LANGUAGE_NONE
            fx.flushDelayed()
            assertEquals(1, fx.batchQueries.size)

            fx.catalog.contentUiLanguageSelection = AppleMusicPreferenceKeys.APPLE_MUSIC_CONTENT_UI_LANGUAGE_ZH_HANS_US
            fx.hooks.observe(extra.last())
            assertEquals(1, fx.delayedCallbacks.size)
            fx.flushDelayed()
            assertEquals(2, fx.batchQueries.size)
            assertEquals(listOf("pl.pending25"), fx.batchQueries[1].third)
        }
    }
}
