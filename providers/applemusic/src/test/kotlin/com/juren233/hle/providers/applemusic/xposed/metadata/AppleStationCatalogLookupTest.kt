/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.app.Application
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.Files
import javax.tools.ToolProvider
import kotlin.coroutines.Continuation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class AppleStationCatalogLookupTest {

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

    private class Fixture(
        version: AppleMusicVersion,
        sources: Map<String, String>,
        mediaApiClassName: String,
        poolReplacements: Map<String, String> = emptyMap(),
        cleanupDirs: List<String> = emptyList(),
    ) : AutoCloseable {
        private val tempDir: File = Files.createTempDirectory("station-lookup-test-").toFile()
        val fixtureClassLoader: URLClassLoader
        val host = RecordingHost()
        val posted = mutableListOf<Runnable>()
        val delayed = mutableListOf<Runnable>()
        val removed = mutableListOf<Runnable>()
        val runtime: AppleMusicProviderRuntime
        val catalog: AppleInternalCatalogResolver
        val lookup: AppleStationCatalogLookup

        @Suppress("unused")
        @JvmField
        var dummyStorefront: String = "cn"

        @Suppress("unused")
        fun dummyQuery(a: String, b: Map<*, *>, c: Continuation<*>): Any? = null

        init {
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
                "JDK javac compiler is required for dynamic fixture classes"
            }
            val sourceFiles = sources.map { (relativePath, content) ->
                File(tempDir, relativePath).apply {
                    parentFile?.mkdirs()
                    writeText(content)
                }
            }
            val fileManager = compiler.getStandardFileManager(null, null, null)
            val success = fileManager.use { fm ->
                val units = fm.getJavaFileObjectsFromFiles(sourceFiles)
                compiler.getTask(null, fm, null, listOf("-d", tempDir.absolutePath), null, units).call()
            }
            check(success) { "Failed to compile fake Apple Music classes" }
            cleanupDirs.forEach { File(tempDir, it).deleteRecursively() }
            if (poolReplacements.isNotEmpty()) {
                tempDir.walkTopDown()
                    .filter { it.isFile && it.extension == "class" }
                    .forEach { rewriteClassPoolUtf8(it, poolReplacements) }
            }
            fixtureClassLoader = URLClassLoader(
                arrayOf(tempDir.toURI().toURL()),
                AppleStationCatalogLookupTest::class.java.classLoader,
            )

            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
                isAccessible = true
                get(null) as Unsafe
            }
            val app = (unsafe.allocateInstance(TestApplication::class.java) as TestApplication).apply {
                testClassLoader = fixtureClassLoader
            }
            val resolver = AppleMusicHookResolver(version, fixtureClassLoader)
            runtime = AppleMusicProviderRuntime(host, fixtureClassLoader).apply {
                attach(app, resolver)
            }
            val mediaApiInstance = fixtureClassLoader.loadClass(mediaApiClassName).getDeclaredConstructor().newInstance()
            val dummyField = Fixture::class.java.getDeclaredField("dummyStorefront")
            val dummyMethod = Fixture::class.java.getDeclaredMethod(
                "dummyQuery",
                String::class.java,
                Map::class.java,
                Continuation::class.java,
            )
            catalog = (unsafe.allocateInstance(AppleInternalCatalogResolver::class.java) as AppleInternalCatalogResolver).apply {
                catalogAccess = CatalogAccess(
                    mediaApi = mediaApiInstance,
                    storefrontField = dummyField,
                    directQueryMethod = dummyMethod,
                    continuationType = Continuation::class.java,
                    emptyCoroutineContext = "test-empty-context",
                )
            }
            lookup = AppleStationCatalogLookup(
                runtime = runtime,
                catalog = catalog,
                postMain = { runnable ->
                    posted += runnable
                    runnable.run()
                },
                postMainDelayed = { runnable, _ ->
                    delayed += runnable
                },
                removeMainCallbacks = { runnable ->
                    removed += runnable
                },
            )
        }

        fun load(name: String): Class<*> = fixtureClassLoader.loadClass(name)

        override fun close() {
            runCatching { fixtureClassLoader.close() }
            tempDir.deleteRecursively()
        }

        private fun rewriteClassPoolUtf8(classFile: File, replacements: Map<String, String>) {
            val bytes = classFile.readBytes()
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val outBytes = ByteArrayOutputStream(bytes.size)
            val out = DataOutputStream(outBytes)

            out.writeInt(input.readInt())
            out.writeShort(input.readUnsignedShort())
            out.writeShort(input.readUnsignedShort())
            val cpCount = input.readUnsignedShort()
            out.writeShort(cpCount)

            var index = 1
            while (index < cpCount) {
                val tag = input.readUnsignedByte()
                out.writeByte(tag)
                when (tag) {
                    1 -> {
                        val length = input.readUnsignedShort()
                        val utfBytes = ByteArray(length)
                        input.readFully(utfBytes)
                        var text = String(utfBytes, Charsets.UTF_8)
                        replacements.forEach { (from, to) -> text = text.replace(from, to) }
                        val newBytes = text.toByteArray(Charsets.UTF_8)
                        out.writeShort(newBytes.size)
                        out.write(newBytes)
                    }
                    3, 4, 9, 10, 11, 12, 17, 18 -> {
                        val buf = ByteArray(4)
                        input.readFully(buf)
                        out.write(buf)
                    }
                    5, 6 -> {
                        val buf = ByteArray(8)
                        input.readFully(buf)
                        out.write(buf)
                        index += 1
                    }
                    7, 8, 16, 19, 20 -> {
                        val buf = ByteArray(2)
                        input.readFully(buf)
                        out.write(buf)
                    }
                    15 -> {
                        val buf = ByteArray(3)
                        input.readFully(buf)
                        out.write(buf)
                    }
                    else -> error("Unsupported constant pool tag: $tag")
                }
                index += 1
            }
            out.write(input.readAllBytes())
            classFile.writeBytes(outBytes.toByteArray())
        }
    }

    private fun invokeResultHook(
        hook: Pair<Executable, OfficialProviderInterceptor>,
        owner: Any,
        response: Any,
    ) {
        val call = Proxy.newProxyInstance(
            OfficialProviderCall::class.java.classLoader,
            arrayOf(OfficialProviderCall::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getExecutable" -> hook.first
                "getThisObject" -> owner
                "getArgs" -> listOf(response, null, null, null)
                "proceed", "proceedWith" -> null
                "toString" -> "FakeResultCall"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> args?.firstOrNull() === this
                else -> error("Unexpected OfficialProviderCall method: ${method.name}")
            }
        } as OfficialProviderCall
        hook.second.intercept(call)
    }

    private fun commonResponseSources(): Map<String, String> = mapOf(
        "com/apple/android/music/mediaapi/repository/MediaApiRepository.java" to """
            package com.apple.android.music.mediaapi.repository;
            public class MediaApiRepository {
                public static class CATALOGUE_TYPE {
                    public static final CATALOGUE_TYPE STORE = new CATALOGUE_TYPE();
                }
                public static class SearchSessionType {
                    public static final SearchSessionType CATALOGUE = new SearchSessionType();
                }
            }
        """.trimIndent(),
        "com/apple/android/music/mediaapi/models/internals/SearchResultsResponse.java" to """
            package com.apple.android.music.mediaapi.models.internals;
            import java.util.List;
            public class SearchResultsResponse {
                public static class SearchSectionResultResponse {
                    private final List<?> data;
                    public SearchSectionResultResponse(List<?> data) { this.data = data; }
                    public List<?> getData() { return data; }
                }
                private final SearchSectionResultResponse artist;
                public SearchResultsResponse(SearchSectionResultResponse artist) { this.artist = artist; }
                public SearchSectionResultResponse getArtist() { return artist; }
            }
        """.trimIndent(),
        "com/apple/android/music/mediaapi/repository/MediaApiSearchResultsResponse.java" to """
            package com.apple.android.music.mediaapi.repository;
            import com.apple.android.music.mediaapi.models.internals.SearchResultsResponse;
            public class MediaApiSearchResultsResponse {
                private final SearchResultsResponse results;
                public MediaApiSearchResultsResponse(SearchResultsResponse results) { this.results = results; }
                public SearchResultsResponse getResults() { return results; }
            }
        """.trimIndent(),
    )

    @Test
    fun `two-arg search session constructor installs and executes artist search on 1631`() {
        val sources = commonResponseSources() + mapOf(
            "zlc.java" to "public class zlc {}",
            "u15.java" to "public interface u15 { Object getCoroutineContext(); }",
            "pui.java" to "public class pui { public static final pui ARTISTS = new pui(); }",
            "r8p/zlc.java" to "package r8p; public class zlc {}",
            "r8p/u15.java" to "package r8p; public interface u15 { Object getCoroutineContext(); }",
            "r8p/pui.java" to "package r8p; public class pui { public static final pui ARTISTS = new pui(); }",
            "com/apple/android/music/mediaapi/repository/MediaApiSearchSessionImpl.java" to """
                package com.apple.android.music.mediaapi.repository;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Map;
                import r8p.pui;
                import r8p.u15;
                import r8p.zlc;
                public class MediaApiSearchSessionImpl {
                    public static final List<String> EVENTS = new ArrayList<>();
                    public static Object lastSession;
                    public static String lastQuery;
                    public static Object lastArtistKind;
                    public static Object lastCatalogueType;
                    public static Map<?, ?> lastParams;
                    public MediaApiSearchSessionImpl(zlc api, u15 scope) {
                        lastSession = this;
                        EVENTS.add("init2:" + scope.getCoroutineContext());
                    }
                    public void searchCatalogue(String query, pui artistKind, MediaApiRepository.CATALOGUE_TYPE catalogueType, Map<?, ?> params) {
                        lastQuery = query;
                        lastArtistKind = artistKind;
                        lastCatalogueType = catalogueType;
                        lastParams = params;
                        EVENTS.add("search:" + query);
                    }
                    public void postSearchCatalogueResults(
                        MediaApiSearchResultsResponse response,
                        pui artistKind,
                        MediaApiRepository.CATALOGUE_TYPE catalogueType,
                        MediaApiRepository.SearchSessionType sessionType
                    ) {}
                    public void cancelAllSearches() {
                        EVENTS.add("cancel");
                    }
                }
            """.trimIndent(),
        )
        val poolReplacements = mapOf(
            "Lr8p/zlc;" to "Lzlc;",
            "r8p/zlc" to "zlc",
            "Lr8p/u15;" to "Lu15;",
            "r8p/u15" to "u15",
            "Lr8p/pui;" to "Lpui;",
            "r8p/pui" to "pui",
        )

        Fixture(
            AppleMusicVersion("7.1.0-beta", 1631L),
            sources,
            "zlc",
            poolReplacements = poolReplacements,
            cleanupDirs = listOf("r8p"),
        ).use { f ->
            f.lookup.install()
            assertEquals(1, f.host.intercepted.size)
            assertEquals("postSearchCatalogueResults", f.host.intercepted.single().first.name)

            var received: List<Any>? = null
            f.lookup.searchArtists("周杰伦") { received = it }

            val sessionClass = f.load("com.apple.android.music.mediaapi.repository.MediaApiSearchSessionImpl")
            val owner = requireNotNull(sessionClass.getField("lastSession").get(null))
            assertEquals("周杰伦", sessionClass.getField("lastQuery").get(null))
            assertSame(f.load("pui").getField("ARTISTS").get(null), sessionClass.getField("lastArtistKind").get(null))
            assertSame(
                f.load("com.apple.android.music.mediaapi.repository.MediaApiRepository\$CATALOGUE_TYPE")
                    .getField("STORE").get(null),
                sessionClass.getField("lastCatalogueType").get(null),
            )
            @Suppress("UNCHECKED_CAST")
            val params = sessionClass.getField("lastParams").get(null) as Map<String, String>
            assertEquals("artists", params["types"])
            assertEquals("5", params["limit"])
            assertEquals("station", params["include[artists]"])

            val section = f.load("com.apple.android.music.mediaapi.models.internals.SearchResultsResponse\$SearchSectionResultResponse")
                .getDeclaredConstructor(List::class.java)
                .newInstance(listOf<Any>("artist-entity-1") as Any)
            val results = f.load("com.apple.android.music.mediaapi.models.internals.SearchResultsResponse")
                .getDeclaredConstructor(section.javaClass)
                .newInstance(section)
            val response = f.load("com.apple.android.music.mediaapi.repository.MediaApiSearchResultsResponse")
                .getDeclaredConstructor(results.javaClass)
                .newInstance(results)

            invokeResultHook(f.host.intercepted.single(), owner, response)

            assertEquals(listOf("artist-entity-1"), received)
            @Suppress("UNCHECKED_CAST")
            val events = sessionClass.getField("EVENTS").get(null) as List<String>
            assertEquals(listOf("init2:test-empty-context", "search:周杰伦", "cancel"), events)
            assertEquals(1, f.removed.size)
            assertEquals(1, f.delayed.size)
            assertEquals(1, f.posted.size)
        }
    }

    @Test
    fun `three-arg search session constructor passes sessionKind and executes artist search on 1626`() {
        val sources = commonResponseSources() + mapOf(
            "w9/a.java" to "package w9; public class a {}",
            "Nj/G.java" to "package Nj; public interface G { Object getCoroutineContext(); }",
            "z9/f.java" to "package z9; public class f { public static final f ARTISTS = new f(); }",
            "com/apple/android/music/mediaapi/repository/MediaApiSearchSessionImpl.java" to """
                package com.apple.android.music.mediaapi.repository;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Map;
                public class MediaApiSearchSessionImpl {
                    public static final List<String> EVENTS = new ArrayList<>();
                    public static Object lastSession;
                    public static Object lastSessionKind;
                    public static String lastQuery;
                    public MediaApiSearchSessionImpl(
                        MediaApiRepository.SearchSessionType sessionKind,
                        w9.a api,
                        Nj.G scope
                    ) {
                        lastSession = this;
                        lastSessionKind = sessionKind;
                        EVENTS.add("init3:" + scope.getCoroutineContext());
                    }
                    public void searchCatalogue(String query, z9.f artistKind, MediaApiRepository.CATALOGUE_TYPE catalogueType, Map<?, ?> params) {
                        lastQuery = query;
                        EVENTS.add("search:" + query);
                    }
                    public void postSearchCatalogueResults(
                        MediaApiSearchResultsResponse response,
                        z9.f artistKind,
                        MediaApiRepository.CATALOGUE_TYPE catalogueType,
                        MediaApiRepository.SearchSessionType sessionType
                    ) {}
                    public void cancelAllSearches() {
                        EVENTS.add("cancel");
                    }
                }
            """.trimIndent(),
        )

        Fixture(AppleMusicVersion("7.0.3", 1626L), sources, "w9.a").use { f ->
            f.lookup.install()
            assertEquals(1, f.host.intercepted.size)

            var received: List<Any>? = null
            f.lookup.searchArtists("Utada") { received = it }

            val sessionClass = f.load("com.apple.android.music.mediaapi.repository.MediaApiSearchSessionImpl")
            val owner = requireNotNull(sessionClass.getField("lastSession").get(null))
            assertSame(
                f.load("com.apple.android.music.mediaapi.repository.MediaApiRepository\$SearchSessionType")
                    .getField("CATALOGUE").get(null),
                sessionClass.getField("lastSessionKind").get(null),
            )
            assertEquals("Utada", sessionClass.getField("lastQuery").get(null))

            val section = f.load("com.apple.android.music.mediaapi.models.internals.SearchResultsResponse\$SearchSectionResultResponse")
                .getDeclaredConstructor(List::class.java)
                .newInstance(listOf<Any>("artist-1626") as Any)
            val results = f.load("com.apple.android.music.mediaapi.models.internals.SearchResultsResponse")
                .getDeclaredConstructor(section.javaClass)
                .newInstance(section)
            val response = f.load("com.apple.android.music.mediaapi.repository.MediaApiSearchResultsResponse")
                .getDeclaredConstructor(results.javaClass)
                .newInstance(results)

            invokeResultHook(f.host.intercepted.single(), owner, response)

            assertEquals(listOf("artist-1626"), received)
            @Suppress("UNCHECKED_CAST")
            val events = sessionClass.getField("EVENTS").get(null) as List<String>
            assertEquals(listOf("init3:test-empty-context", "search:Utada", "cancel"), events)
        }
    }

    @Test
    fun `partial install failure does not throw UninitializedPropertyAccessException on searchArtists`() {
        val sources = commonResponseSources() + mapOf(
            "zlc.java" to "public class zlc {}",
            "u15.java" to "public interface u15 { Object getCoroutineContext(); }",
            "r8p/zlc.java" to "package r8p; public class zlc {}",
            "r8p/u15.java" to "package r8p; public interface u15 { Object getCoroutineContext(); }",
            "com/apple/android/music/mediaapi/repository/MediaApiSearchSessionImpl.java" to """
                package com.apple.android.music.mediaapi.repository;
                import r8p.u15;
                import r8p.zlc;
                public class MediaApiSearchSessionImpl {
                    public MediaApiSearchSessionImpl(zlc api, u15 scope) {}
                }
            """.trimIndent(),
        )
        val poolReplacements = mapOf(
            "Lr8p/zlc;" to "Lzlc;",
            "r8p/zlc" to "zlc",
            "Lr8p/u15;" to "Lu15;",
            "r8p/u15" to "u15",
        )

        Fixture(
            AppleMusicVersion("7.1.0-beta", 1631L),
            sources,
            "zlc",
            poolReplacements = poolReplacements,
            cleanupDirs = listOf("r8p"),
        ).use { f ->
            val installResult = runCatching { f.lookup.install() }
            assertTrue("Expected install() to fail when RADIO_SEARCH_START is missing", installResult.isFailure)

            var completedWith: List<Any>? = null
            f.lookup.searchArtists("Mayday") { completedWith = it }
            f.lookup.clear()

            assertEquals(emptyList<Any>(), completedWith)
            assertTrue(f.host.intercepted.isEmpty())
        }
    }
}
