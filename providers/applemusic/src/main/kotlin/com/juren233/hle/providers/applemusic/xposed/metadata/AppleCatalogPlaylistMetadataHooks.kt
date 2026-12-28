/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.juren233.hle.providers.applemusic.xposed

import android.os.SystemClock
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/** 目录歌单本地化 Hook：按 catalog playlist ID 批量查询 `/v1/catalog/{storefront}/playlists` 并回绑 UI。 */
internal class AppleCatalogPlaylistMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    private val host: AppleArtistSurfaceHost,
    private val bindings: AppleDataBindingMetadataHooks,
    private val catalog: AppleInternalCatalogResolver,
    private val invalidate: (String, String) -> Unit,
    private val nowMs: () -> Long = SystemClock::uptimeMillis,
    private val postMain: (Runnable) -> Unit = { runtime.mainHandler.post(it) },
    private val postMainDelayed: (Runnable, Long) -> Unit = { runnable, delayMs ->
        runtime.mainHandler.postDelayed(runnable, delayMs)
    },
    private val removeMainCallbacks: (Runnable) -> Unit = { runtime.mainHandler.removeCallbacks(it) },
    private val transformText: (String) -> String = { text ->
        if (AppleLyricTextTransform.isTransformEnabled()) {
            AppleLyricTextTransform.transform(text) ?: text
        } else {
            text
        }
    },
    private val queryPlaylists: (
        storefront: String,
        language: String,
        ids: List<String>,
        onResult: (Map<String, Pair<String, String?>>?) -> Unit,
    ) -> Unit = { storefront, language, ids, onResult ->
        queryCatalogPlaylists(catalog, storefront, language, ids, onResult)
    },
) {
    private companion object {
        const val MAX_ENTRIES = 256
        const val BATCH_WINDOW_MS = 40L
        const val MAX_BATCH_SIZE = 20
        const val RETRY_COOLDOWN_MS = 60_000L
    }

    private class PlaylistEntry(
        val id: String,
        val nativeTitle: String,
        var nativeCurator: String?,
        val generation: Long,
    ) {
        val key: String get() = "playlist:$id"
        @Volatile var localizedTitle: String? = null
        @Volatile var localizedCurator: String? = null
        var nextLookupAt: Long = Long.MIN_VALUE
        var pending: Boolean = false

        fun displayTitle(): String = playlistDisplayTitle(nativeTitle, localizedTitle)
    }

    private data class Bound(
        val entry: PlaylistEntry,
        val generation: Long,
        val allowsCuratorSubtitle: Boolean,
    )

    private val entries = LinkedHashMap<String, PlaylistEntry>(16, 0.75f, true)
    private val entities = WeakIdentityMap<Any, PlaylistEntry>()
    private val bound = WeakHashMap<Any, Bound>()
    private val queuedIds = LinkedHashSet<String>()
    private var flushScheduled = false
    private var inFlight = false
    @Volatile private var generation = 0L
    private var playlistClass: Class<*>? = null
    private var playlistCatalogIdMethodName: String? = null
    private var entityId: Method? = null
    private var curatorMethodName: String? = null
    private var firstObserveHitLogged = false
    private val flushRunnable = Runnable {
        flushScheduled = false
        flush()
    }

    fun install() {
        val resolver = runtime.hookResolver
        val resolvedPlaylist = resolver.resolveClass(AppleMusicHookPoint.PLAYLIST_ENTITY_CLASS)
        playlistClass = resolvedPlaylist.clazz
        playlistCatalogIdMethodName = resolvedPlaylist.target.runtimeMemberName(
            AppleMusicRuntimeMember.PLAYLIST_CATALOG_ID_METHOD,
        )
        entityId = resolver.resolveMethod(AppleMusicHookPoint.ALBUM_COMPOSE_ENTITY_ID).method
        curatorMethodName = runCatching {
            resolver.resolveClass(AppleMusicHookPoint.MEDIA_API_REPOSITORY_HOLDER_CLASS)
                .target
                .runtimeMemberNameOrNull(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD)
        }.getOrNull()
        runtime.hookRegistrar.installResultOverrideHook(
            resolver.resolveMethod(AppleMusicHookPoint.ARTIST_COMPOSE_ENTITY_TITLE).method,
        ) { chain, original ->
            val entry = chain.thisObject?.let { entities[it] }
            if (entry != null && current(entry)) entry.localizedTitle ?: original else original
        }
        ProviderLogger.info("Apple Music 目录歌单本地化 Hook 已安装")
    }

    fun observe(entity: Any): String? {
        if (playlistClass?.isInstance(entity) != true) return null
        val catalogId = playlistCatalogIdMethodName?.let { methodName ->
            AppleReflection.callOrNull(entity, methodName) as? String
        }
        val rawId = runCatching { entityId?.invoke(entity) as? String }.getOrNull()
        val id = extractCatalogPlaylistId(catalogId, rawId) ?: return null
        val attributes = host.mediaApiEntityAttributes(entity) ?: return null
        val nativeTitle = host.mediaApiAttribute(attributes, AppleMediaApiTextAttribute.NAME)
            ?.takeIf(String::isNotBlank)
            ?: return null
        val nativeCurator = curatorName(attributes)
        val entry = entries.getOrPut(id) {
            PlaylistEntry(
                id = id,
                nativeTitle = nativeTitle,
                nativeCurator = nativeCurator,
                generation = generation,
            )
        }
        if (entry.nativeCurator == null && nativeCurator != null) {
            entry.nativeCurator = nativeCurator
        }
        entities[entity] = entry
        while (entries.size > MAX_ENTRIES) {
            entries.remove(entries.keys.first())
        }
        val selection = catalog.contentUiLanguageSelection
        val storefront = storefrontForContentUiLanguage(selection)
        val language = languageTagForContentUiLanguage(selection)
        if (!entry.pending && entry.localizedTitle == null && nowMs() >= entry.nextLookupAt &&
            storefront != null && language != null
        ) {
            entry.pending = true
            queuedIds.add(id)
            scheduleFlush()
        }
        if (AppleProviderEnvironment.diagnosticsEnabled && !firstObserveHitLogged) {
            firstObserveHitLogged = true
            host.logMetadataIdentity(
                "playlist_observe",
                "playlistId=$id, nativeTitle=$nativeTitle, nativeCurator=$nativeCurator, pending=${entry.pending}",
            )
        }
        return entry.key
    }

    fun display(key: String): String? =
        entries[key.removePrefix("playlist:")]?.takeIf(::current)?.displayTitle()

    /** 每次绑定回调首行必须先解绑旧歌单，避免 ViewHolder 复用时迟到回包覆写新卡片。 */
    fun bind(entity: Any, binding: Any, boundSubtitle: String? = null) {
        bound.remove(binding)
        val key = observe(entity) ?: return
        val entry = entries[key.removePrefix("playlist:")] ?: return
        bindings.capture(binding)
        val allowsCuratorSubtitle = shouldLocalizePlaylistSubtitle(boundSubtitle, entry.nativeCurator)
        bound[binding] = Bound(entry, bindings.generation(binding), allowsCuratorSubtitle)
        if (entry.localizedTitle != null || (allowsCuratorSubtitle && entry.localizedCurator != null)) {
            postBinding(binding, entry)
        }
    }

    fun clear() {
        generation++
        removeMainCallbacks(flushRunnable)
        flushScheduled = false
        queuedIds.clear()
        inFlight = false
        val previousBindings = bound.entries.toList()
        bound.clear()
        entities.clear()
        entries.clear()
        previousBindings.forEach { (binding, ref) ->
            if (bindings.generation(binding) == ref.generation) {
                runCatching {
                    val restoredSubtitle = if (ref.allowsCuratorSubtitle) ref.entry.nativeCurator else null
                    val applied = bindings.applyAliasVariables(
                        binding,
                        DataBindingAliasValues(ref.entry.nativeTitle, restoredSubtitle),
                    )
                    if (applied.titleApplied || applied.subtitleApplied) {
                        bindings.executePending(binding)
                    }
                }
            }
        }
    }

    private fun scheduleFlush() {
        if (flushScheduled || inFlight || queuedIds.isEmpty()) return
        flushScheduled = true
        postMainDelayed(flushRunnable, BATCH_WINDOW_MS)
    }

    private fun flush() {
        if (inFlight || queuedIds.isEmpty()) return
        val selection = catalog.contentUiLanguageSelection
        val storefront = storefrontForContentUiLanguage(selection)
        val language = languageTagForContentUiLanguage(selection)
        val batch = mutableListOf<PlaylistEntry>()
        val iterator = queuedIds.iterator()
        while (iterator.hasNext() && batch.size < MAX_BATCH_SIZE) {
            val id = iterator.next()
            iterator.remove()
            val entry = entries[id]
            if (entry != null && current(entry)) {
                batch += entry
            }
        }
        if (batch.isEmpty()) {
            if (queuedIds.isNotEmpty()) scheduleFlush()
            return
        }
        if (storefront == null || language == null) {
            batch.forEach { it.pending = false }
            queuedIds.forEach { id -> entries[id]?.pending = false }
            queuedIds.clear()
            return
        }
        val requestGeneration = generation
        val ids = batch.map(PlaylistEntry::id)
        inFlight = true
        runCatching {
            queryPlaylists(storefront, language, ids) { result ->
                postMain(Runnable {
                    if (requestGeneration != generation) return@Runnable
                    inFlight = false
                    val now = nowMs()
                    batch.forEach { entry ->
                        if (!current(entry)) return@forEach
                        entry.pending = false
                        entry.nextLookupAt = now + RETRY_COOLDOWN_MS
                        val localized = result?.get(entry.id)
                        val rawName = localized?.first?.trim()?.takeIf(String::isNotEmpty)
                        if (rawName != null) {
                            val nextTitle = transformText(rawName).trim().takeIf(String::isNotEmpty)
                            val nextCurator = localized.second
                                ?.trim()
                                ?.takeIf(String::isNotEmpty)
                                ?.let(transformText)
                                ?.trim()
                                ?.takeIf(String::isNotEmpty)
                            if (nextTitle != null &&
                                (entry.localizedTitle != nextTitle || entry.localizedCurator != nextCurator)
                            ) {
                                entry.localizedTitle = nextTitle
                                entry.localizedCurator = nextCurator
                                publish(entry)
                            }
                        }
                    }
                    if (queuedIds.isNotEmpty()) scheduleFlush()
                })
            }
        }.onFailure { error ->
            inFlight = false
            val now = nowMs()
            batch.forEach { entry ->
                if (current(entry)) {
                    entry.pending = false
                    entry.nextLookupAt = now + RETRY_COOLDOWN_MS
                }
            }
            ProviderLogger.error("Apple Music 目录歌单批量查询失败", error)
            if (queuedIds.isNotEmpty()) scheduleFlush()
        }
    }

    private fun publish(entry: PlaylistEntry) {
        if (!current(entry)) return
        invalidate(entry.key, entry.displayTitle())
        bound.entries.toList()
            .filter { it.value.entry === entry }
            .forEach { postBinding(it.key, entry) }
        diagnostic("playlist_title") {
            "playlistId=${entry.id}, localizedTitle=${entry.localizedTitle}, localizedCurator=${entry.localizedCurator}"
        }
    }

    private fun postBinding(binding: Any, entry: PlaylistEntry) {
        val weak = WeakReference(binding)
        val expected = bound[binding] ?: return
        postMain(Runnable {
            val currentBinding = weak.get() ?: return@Runnable
            if (!current(entry) || bound[currentBinding] !== expected ||
                bindings.generation(currentBinding) != expected.generation
            ) {
                return@Runnable
            }
            runCatching {
                val subtitle = if (expected.allowsCuratorSubtitle) {
                    entry.localizedCurator?.takeIf(String::isNotBlank)
                } else {
                    null
                }
                val applied = bindings.applyAliasVariables(
                    currentBinding,
                    DataBindingAliasValues(entry.displayTitle(), subtitle),
                )
                if (applied.titleApplied || applied.subtitleApplied) {
                    bindings.executePending(currentBinding)
                }
                diagnostic("playlist_binding") {
                    "playlistId=${entry.id}, titleApplied=${applied.titleApplied}, subtitleApplied=${applied.subtitleApplied}"
                }
            }.onFailure { ProviderLogger.error("Apple Music 目录歌单卡片名称回绑失败", it) }
        })
    }

    private fun curatorName(attributes: Any): String? {
        val methodName = curatorMethodName ?: runCatching {
            catalog.catalogMember(
                AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD,
            )
        }.getOrNull() ?: return null
        return (AppleReflection.callOrNull(attributes, methodName) as? String)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    }

    private fun current(entry: PlaylistEntry): Boolean =
        entry.generation == generation && entries[entry.id] === entry

    private inline fun diagnostic(event: String, detail: () -> String) {
        if (AppleProviderEnvironment.diagnosticsEnabled) host.logMetadataIdentity(event, detail())
    }
}

internal fun extractCatalogPlaylistId(catalogId: String?, entityId: String?): String? =
    sequenceOf(catalogId, entityId)
        .mapNotNull { it?.trim() }
        .firstOrNull { candidate ->
            candidate.startsWith("pl.") &&
                candidate.length > 3 &&
                candidate.none { ch ->
                    ch.isWhitespace() || ch == ',' || ch == '&' || ch == '?' || ch == '/' || ch == '#'
                }
        }

internal fun playlistDisplayTitle(nativeTitle: String, localizedTitle: String?): String =
    localizedTitle?.takeIf(String::isNotBlank) ?: nativeTitle

internal fun shouldLocalizePlaylistSubtitle(
    boundSubtitle: String?,
    nativeCurator: String?,
): Boolean {
    val subtitle = boundSubtitle?.trim()?.takeIf(String::isNotEmpty) ?: return false
    val curator = nativeCurator?.trim()?.takeIf(String::isNotEmpty) ?: return false
    return subtitle == curator
}

internal fun queryCatalogPlaylists(
    catalog: AppleInternalCatalogResolver,
    storefront: String,
    language: String,
    ids: List<String>,
    onResult: (Map<String, Pair<String, String?>>?) -> Unit,
) {
    fun call(value: Any, member: AppleMusicRuntimeMember): Any? = runCatching {
        AppleReflection.call(value, catalog.catalogMember(member))
    }.getOrNull()

    catalog.queryResponse(
        storefront = storefront,
        language = language,
        description = "playlist-batch=${ids.size}",
        path = "playlists",
        queryParams = linkedMapOf(
            "ids" to ids.joinToString(","),
            "l" to language,
            "platform" to "android",
        ),
    ) { response ->
        if (response == null) {
            onResult(null)
            return@queryResponse
        }
        val parsed = LinkedHashMap<String, Pair<String, String?>>()
        val entities = catalog.collectionValues(
            call(response, AppleMusicRuntimeMember.CATALOG_RESPONSE_DATA_METHOD),
        )
        entities.forEach { entity ->
            val id = (call(entity, AppleMusicRuntimeMember.CATALOG_ENTITY_ID_METHOD) as? String)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return@forEach
            val attributes = call(entity, AppleMusicRuntimeMember.CATALOG_ENTITY_ATTRIBUTES_METHOD)
                ?: return@forEach
            val name = (AppleMediaApiAttributeSnapshots.get(attributes)?.name
                ?: call(attributes, AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_NAME_METHOD) as? String)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return@forEach
            val curatorName = (call(attributes, AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD) as? String)
                ?.trim()
                ?.takeIf(String::isNotEmpty)
            parsed[id] = name to curatorName
        }
        onResult(parsed)
    }
}
