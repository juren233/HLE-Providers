/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.LinkedHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

internal class AppleListenNowHooks(
    internal val runtime: AppleMusicProviderRuntime,
    private val metadataStore: AppleMetadataOverrideStore,
    private val catalogResolver: AppleInternalCatalogResolver,
    internal val host: AppleListenNowHost,
) {
    private companion object {
        const val MAX_LISTEN_NOW_ARTWORK_CONTINUITY_ENTRIES = 1_024
        const val LISTEN_NOW_ARTWORK_CONTINUITY_TTL_MS = 10 * 60 * 1_000L
    }

    private val metadataDiagnosticGate = createListenNowDiagnosticGate()

    private val inAppListenNowArtworkContinuityCache =
        Collections.synchronizedMap(
            object : LinkedHashMap<
                InAppListenNowArtworkContinuityKey,
                InAppArtworkContinuityEntry,
                >(MAX_LISTEN_NOW_ARTWORK_CONTINUITY_ENTRIES, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<
                        InAppListenNowArtworkContinuityKey,
                        InAppArtworkContinuityEntry,
                        >?,
                ): Boolean = size > MAX_LISTEN_NOW_ARTWORK_CONTINUITY_ENTRIES
            }
        )
    internal val inAppListenNowArtworkKeysByLiveData =
        WeakIdentityMap<Any, InAppListenNowArtworkContinuityKey>()
    private val inAppListenNowSeededArtwork =
        WeakIdentityMap<Any, InAppListenNowSeededArtwork>()
    private val entityArtworkIdentityCache =
        WeakIdentityMap<Any, InAppListenNowArtworkIdentity>()
    @Volatile
    internal var inAppListenNowArtworkContinuityHookInstalled = false
    internal val inAppListenNowDataBindingRefs =
        java.util.concurrent.ConcurrentHashMap<
            String,
            ConcurrentLinkedQueue<WeakReference<Any>>,
            >()
    internal val inAppListenNowDataBindingMediaIds =
        Collections.synchronizedMap(WeakHashMap<Any, String>())
    internal val inAppListenNowDataBindingPendingRefreshes =
        Collections.synchronizedMap(WeakHashMap<Any, PendingDataBindingRefresh>())
    internal val inAppListenNowModelBuildStates =
        WeakIdentityMap<Any, InAppListenNowModelBuildState>()
    internal val inAppListenNowModelBuildStatesByLiveData =
        WeakIdentityMap<Any, InAppListenNowModelBuildState>()
    internal val debugListenNowArtworkLiveData =
        WeakIdentityMap<Any, DebugListenNowArtworkTrace>()
    internal val debugListenNowArtworkDelegates =
        WeakIdentityMap<Any, DebugListenNowArtworkTrace>()
    internal val debugListenNowArtworkImageViews =
        WeakIdentityMap<Any, DebugListenNowArtworkTrace>()
    internal val debugListenNowLatestArtworkTraces =
        ConcurrentHashMap<String, DebugListenNowArtworkTrace>()
    private val collectionItemRuntimeTarget by lazy {
        runtime.hookResolver.resolveClass(
            AppleMusicHookPoint.LISTEN_NOW_COLLECTION_ITEM_VIEW
        ).target
    }
    private val libraryEntityRuntimeClasses by lazy {
        runtime.hookResolver.resolveClasses(AppleMusicHookPoint.LIBRARY_ENTITY_CLASSES)
    }

    fun installArtworkContinuityHooks() {
        runCatching {
            val resolvedBuilder = runtime.hookResolver.resolveMethod(
                AppleMusicHookPoint.LISTEN_NOW_MODEL_BUILDER
            )
            val resolvedArtworkSubmit = runtime.hookResolver.resolveMethod(
                AppleMusicHookPoint.LISTEN_NOW_ARTWORK_RESOLVER
            )
            val modelClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MODEL
            ).clazz
            val mediaEntityClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MEDIA_ENTITY
            ).clazz
            val liveDataClass = runtime.classLoader.loadClass("androidx.lifecycle.MutableLiveData")
            val delegateClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_DELEGATING_ITEM
            ).clazz
            val builderMethod = resolvedBuilder.method
            val resolverSubmitMethod = resolvedArtworkSubmit.method
            val modelLiveDataField = generateSequence(modelClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .single { field -> liveDataClass.isAssignableFrom(field.type) }
                .apply { isAccessible = true }
            val delegateLiveDataField = generateSequence(delegateClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .single { field -> liveDataClass.isAssignableFrom(field.type) }
                .apply { isAccessible = true }
            val liveDataGetValue = AppleReflection.findMethod(liveDataClass, "getValue", 0)
            val liveDataSetValue = AppleReflection.findMethod(liveDataClass, "setValue", 1)

            runtime.hookRegistrar.installHook(
                builderMethod,
                before = { chain ->
                    AppleMainThreadCost.section("listen_now_prime") {
                        chain.args.getOrNull(3)
                            ?.takeIf(mediaEntityClass::isInstance)
                            ?.let(::primeInAppListenNowMetadata)
                    }
                },
                after = { chain, result ->
                    val model = result?.takeIf(modelClass::isInstance) ?: return@installHook
                    val entity = chain.args.getOrNull(3)
                        ?.takeIf(mediaEntityClass::isInstance)
                        ?: return@installHook
                    val identity = entityArtworkIdentityCache[entity]
                        ?: inAppListenNowArtworkIdentity(entity).also {
                            entityArtworkIdentityCache[entity] = it
                        }
                    val liveData = runCatching { modelLiveDataField.get(model) }.getOrNull()
                        ?: return@installHook
                    recordInAppListenNowModelBuildState(
                        model = model,
                        entity = entity,
                        liveData = liveData,
                        builderKey = identity.key,
                    )
                    val currentUrls = normalizedInAppArtworkValueUrls(
                        runCatching { liveDataGetValue.invoke(liveData) }.getOrNull()
                    )
                    if (AppleProviderEnvironment.diagnosticsEnabled) {
                        val event = "listen_now_artwork_builder_identity"
                        val identitySummary = debugInAppListenNowArtworkIdentity(identity)
                        // Rebuilding a card creates a fresh LiveData. Only content/artwork
                        // changes should make this repeated callback produce another trace.
                        if (metadataDiagnosticGate.shouldLog(
                                key = "$event/${identity.id}/${identity.persistentId}/${identity.contentType}",
                                signature = "$identitySummary/currentUrlHash=${currentUrls.hashCode()}",
                                nowMs = SystemClock.uptimeMillis(),
                            )
                        ) {
                            if (AppleProviderEnvironment.diagnosticsEnabled) host.logMetadataIdentity(
                                event = event,
                                details = "moduleVersion=${AppleProviderEnvironment.versionKey}, " +
                                    "liveData=${objectIdentity(liveData)}, " +
                                    "currentUrlHash=${currentUrls.hashCode()}, " + identitySummary,
                            )
                        }
                    }
                    val key = identity.key ?: return@installHook
                    inAppListenNowArtworkKeysByLiveData[liveData] = key
                    if (currentUrls.isNotEmpty()) {
                        val stored = putInAppListenNowArtworkContinuity(key, currentUrls)
                        if (stored && AppleProviderEnvironment.diagnosticsEnabled) {
                            host.logMetadataIdentity(
                                event = "listen_now_artwork_builder_cache_store",
                                details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                                    "contentType=${key.contentType}, artworkHash=" +
                                    "${key.artworkIdentity.hashCode()}, urls=${currentUrls.size}, " +
                                    "urlHash=${currentUrls.hashCode()}",
                            )
                        }
                        return@installHook
                    }
                    val cacheProbe = AppleMainThreadCost.section("listen_now_artwork_probe") {
                        synchronized(inAppListenNowArtworkContinuityCache) {
                        InAppListenNowArtworkCacheProbe(
                            exact = inAppListenNowArtworkContinuityCache[key],
                            cacheSize = inAppListenNowArtworkContinuityCache.size,
                            // 同基础封面哈希只用于 debug 日志；release 不扫描整个缓存。
                            sameBaseArtworkHashes = if (!AppleProviderEnvironment.diagnosticsEnabled) emptyList() else
                                inAppListenNowArtworkContinuityCache.keys
                                .asSequence()
                                .filter { candidate ->
                                    candidate.id == key.id &&
                                        candidate.persistentId == key.persistentId &&
                                        candidate.contentType == key.contentType
                                }
                                .map { candidate -> candidate.artworkIdentity.hashCode() }
                                .distinct()
                                .toList(),
                        )
                        }
                    }
                    if (AppleProviderEnvironment.diagnosticsEnabled) {
                        host.logMetadataIdentity(
                            event = "listen_now_artwork_cache_lookup",
                            details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                                "contentType=${key.contentType}, artworkHash=" +
                                "${key.artworkIdentity.hashCode()}, exactHit=" +
                                "${cacheProbe.exact != null}, cacheSize=${cacheProbe.cacheSize}, " +
                                "sameBaseArtworkHashes=${cacheProbe.sameBaseArtworkHashes}",
                        )
                    }
                    val restoredUrls = selectInAppArtworkContinuityUrls(
                        currentUrls = currentUrls,
                        cachedUrls = cacheProbe.exact?.urls,
                        cachedAtUptimeMillis = cacheProbe.exact?.capturedAtUptimeMillis,
                        nowUptimeMillis = SystemClock.uptimeMillis(),
                        ttlMillis = LISTEN_NOW_ARTWORK_CONTINUITY_TTL_MS,
                    ) ?: run {
                        if (cacheProbe.exact != null) {
                            synchronized(inAppListenNowArtworkContinuityCache) {
                                inAppListenNowArtworkContinuityCache.remove(key)
                            }
                        }
                        return@installHook
                    }
                    liveDataSetValue.invoke(liveData, restoredUrls.toTypedArray())
                    inAppListenNowSeededArtwork[liveData] = InAppListenNowSeededArtwork(
                        key = key,
                        urls = restoredUrls,
                    )
                    if (AppleProviderEnvironment.diagnosticsEnabled) {
                        host.logMetadataIdentity(
                            event = "listen_now_artwork_continuity_seeded",
                            details = "contentId=${key.id}, persistentId=${key.persistentId}, " +
                                "contentType=${key.contentType}, artworkHash=" +
                                "${key.artworkIdentity.hashCode()}, urls=${restoredUrls.size}, " +
                                "urlHash=${restoredUrls.hashCode()}",
                        )
                    }
                },
            )

            runtime.hookRegistrar.installConditionalVoidSkipHook(resolverSubmitMethod) { chain ->
                val delegate = chain.args.firstOrNull()
                    ?.takeIf(delegateClass::isInstance)
                    ?: return@installConditionalVoidSkipHook false
                val liveData = runCatching { delegateLiveDataField.get(delegate) }.getOrNull()
                    ?: return@installConditionalVoidSkipHook false
                resolveInAppListenNowCatalogIdentity(
                    liveData = liveData,
                    delegateKey = inAppListenNowArtworkContinuityKey(delegate),
                )
                val seeded = inAppListenNowSeededArtwork[liveData]
                    ?: return@installConditionalVoidSkipHook false
                val effectiveKey = preferredInAppListenNowArtworkKey(
                    builderKey = inAppListenNowArtworkKeysByLiveData[liveData],
                    delegateKey = inAppListenNowArtworkContinuityKey(delegate),
                )
                val currentUrls = normalizedInAppArtworkValueUrls(
                    runCatching { liveDataGetValue.invoke(liveData) }.getOrNull()
                )
                val skip = shouldSkipInAppListenNowArtworkLookup(
                    keyMatches = effectiveKey == seeded.key,
                    currentUrls = currentUrls,
                    seededUrls = seeded.urls,
                )
                if (skip && AppleProviderEnvironment.diagnosticsEnabled) {
                    host.logMetadataIdentity(
                        event = "listen_now_artwork_lookup_skipped",
                        details = "contentId=${seeded.key.id}, " +
                            "persistentId=${seeded.key.persistentId}, " +
                            "contentType=${seeded.key.contentType}, " +
                            "urlHash=${seeded.urls.hashCode()}",
                    )
                }
                skip
            }
            inAppListenNowArtworkContinuityHookInstalled = true
            ProviderLogger.info(
                "Apple Music 主页 Listen Now 封面连续性 Hook 已安装: " +
                    "builder=${builderMethod.name}/${builderMethod.parameterCount}, " +
                    "resolver=${resolverSubmitMethod.name}/${resolverSubmitMethod.parameterCount}, " +
                    "fallback=${resolvedBuilder.compatibilityFallback ||
                        resolvedArtworkSubmit.compatibilityFallback}"
            )
        }.onFailure {
            ProviderLogger.error("Apple Music 主页 Listen Now 封面连续性 Hook 安装失败", it)
        }
    }

    /**
     * Listen Now 的原 builder 会把 MediaEntity 当前文本复制到 Epoxy model。
     * 因此必须在原方法运行前登记类型并消费已预热缓存，且不改动封面 LiveData。
     */
    /**
     * 已就绪的首页卡片实体：上次预处理时既不缺本地化结果、也不需要再查原名缓存。首页每次重建
     * 都会对全部卡片（221039 约 190 张，一次冷启动重建 4–5 次）重新执行预处理，每张约 2 ms；
     * 同一实体对象、同一 ID、生效别名与“恢复原名”开关都未变时，重做不会产生新的结果。
     */
    internal class PrimedListenNowEntity(
        val mediaId: String,
        val alias: Alias?,
        val restoreOriginal: Boolean,
    )

    internal class DeferredListenNowPrime(
        val entity: WeakReference<Any>,
        val mediaId: String,
        val kind: InAppLibraryEntityKind,
        val attributes: WeakReference<Any>,
        val entityType: LocalizedEntityType,
    )

    internal val primedListenNowEntities = WeakIdentityMap<Any, PrimedListenNowEntity>()
    internal val enrichedListenNowEntities = WeakIdentityMap<Any, String>()
    internal val nonCatalogListenNowEntities = WeakIdentityMap<Any, Boolean>()
    private val entityKindCache = ConcurrentHashMap<Class<*>, Int>()
    internal val deferredListenNowPrimes = ConcurrentHashMap<String, DeferredListenNowPrime>()
    private val deferredPrimeQueue = AppleBudgetedResultQueue(
        post = { runtime.mainHandler.post(it) },
        budgetNs = 4_000_000L,
        failureMessage = "Apple Music 主页卡片延后预处理失败",
    )

    private fun resolveListenNowEntityKind(entity: Any): InAppLibraryEntityKind? {
        val code = entityKindCache.computeIfAbsent(entity.javaClass) {
            when (
                inAppLibraryEntityKindForProfileClasses(
                    entity = entity,
                    resolvedClasses = libraryEntityRuntimeClasses,
                )
            ) {
                InAppLibraryEntityKind.ALBUM -> 1
                InAppLibraryEntityKind.SONG -> 2
                InAppLibraryEntityKind.ARTIST -> 3
                null -> 0
            }
        }
        return when (code) {
            1 -> InAppLibraryEntityKind.ALBUM
            2 -> InAppLibraryEntityKind.SONG
            3 -> InAppLibraryEntityKind.ARTIST
            else -> null
        }
    }

    private fun isListenNowEntitySettled(entity: Any, resolvedCatalogId: String?): Boolean {
        val primed = primedListenNowEntities[entity] ?: return false
        return (resolvedCatalogId == null || resolvedCatalogId.trim() == primed.mediaId) &&
            primed.restoreOriginal == host.isRestoreOriginalMetadataEnabled() &&
            primed.alias == host.effectiveAlias(primed.mediaId)
    }

    private fun primeInAppListenNowMetadata(
        entity: Any,
        resolvedCatalogId: String? = null,
        immediateFullPrime: Boolean = false,
    ) {
        if (isListenNowEntitySettled(entity, resolvedCatalogId)) return
        if (resolvedCatalogId == null && nonCatalogListenNowEntities[entity] == true) return
        val kind = resolveListenNowEntityKind(entity) ?: run {
            if (resolvedCatalogId == null) nonCatalogListenNowEntities[entity] = true
            return
        }
        val attributes = host.mediaApiEntityAttributes(entity) ?: return
        val mediaId = resolvedCatalogId
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: host.mediaApiEntityCatalogId(entity, attributes)
            ?: run {
                if (resolvedCatalogId == null) nonCatalogListenNowEntities[entity] = true
                return
            }
        nonCatalogListenNowEntities.remove(entity)
        // 同步阶段只做轻量登记与内存缓存直写，确保原 builder 复制文本时首帧即命中已有覆盖、绝不闪回原文。
        host.registerLibraryEntity(
            mediaId = mediaId,
            entity = entity,
            kind = kind,
            knownAttributes = attributes,
            requestResolution = false,
            retainEntityRef = true,
        )

        val entityType = localizedEntityTypeForInAppLibraryKind(kind)
        val originalCacheProbeDue = host.isRestoreOriginalMetadataEnabled() &&
            !metadataStore.hasOriginalMetadata(mediaId) &&
            host.shouldRetryOriginalMetadataCacheProbe(mediaId)
        val originalCacheHit = if (originalCacheProbeDue) {
            catalogResolver.cachedOriginalEntity(
                mediaId = mediaId,
                entityType = entityType,
                lookupIds = metadataStore.lookupIds(mediaId),
            )?.also { alias ->
                metadataStore.clearOriginalPending(mediaId)
                host.rememberOriginalMetadataOverride(
                    mediaId = mediaId,
                    alias = alias,
                    confirmed = true,
                )
                alias.language.takeIf(String::isNotBlank)?.let { language ->
                    host.rememberOriginalLanguageForArtist(mediaId, language)
                }
            }
        } else {
            null
        }
        val originalApplied = originalCacheHit?.let {
            host.applyAliasToLibraryEntity(entity, kind, it)
        } == true

        val needsEnrich = enrichedListenNowEntities[entity] != mediaId
        val needsAsyncOriginalProbe = originalCacheProbeDue && originalCacheHit == null
        val cacheMiss = host.shouldRequestOverride(mediaId)
        if (!needsEnrich && !needsAsyncOriginalProbe && !cacheMiss) {
            primedListenNowEntities[entity] = PrimedListenNowEntity(
                mediaId = mediaId,
                alias = host.effectiveAlias(mediaId),
                restoreOriginal = host.isRestoreOriginalMetadataEnabled(),
            )
            return
        }
        if (immediateFullPrime) {
            deferredListenNowPrimes.remove(mediaId)
            completeListenNowPrime(
                entity = entity,
                mediaId = mediaId,
                kind = kind,
                attributes = attributes,
                entityType = entityType,
                originalCacheHit = originalCacheHit,
                originalApplied = originalApplied,
            )
            return
        }
        // 其余未就绪的重操作（关联艺人/流派补全、异步 SQLite 原名探测、远端目录排期）分片延后执行，
        // 避免首页 190+ 张卡片在单帧 buildStandardSwoosh 内同步堆积造成掉帧；屏幕上实际绑定到的可见卡
        // 会在 onModelBound 立即插队优先完成。
        primedListenNowEntities.remove(entity)
        val deferred = DeferredListenNowPrime(
            entity = WeakReference(entity),
            mediaId = mediaId,
            kind = kind,
            attributes = WeakReference(attributes),
            entityType = entityType,
        )
        if (deferredListenNowPrimes.put(mediaId, deferred) == null) {
            deferredPrimeQueue.enqueue {
                val pending = deferredListenNowPrimes.remove(mediaId) ?: return@enqueue
                val liveEntity = pending.entity.get() ?: return@enqueue
                val liveAttributes = pending.attributes.get() ?: return@enqueue
                AppleMainThreadCost.section("listen_now_deferred_prime") {
                    completeListenNowPrime(
                        entity = liveEntity,
                        mediaId = pending.mediaId,
                        kind = pending.kind,
                        attributes = liveAttributes,
                        entityType = pending.entityType,
                        originalCacheHit = null,
                        originalApplied = false,
                    )
                }
            }
        }
    }

    private fun prioritizeDeferredListenNowPrime(mediaId: String) {
        val pending = deferredListenNowPrimes.remove(mediaId) ?: return
        val liveEntity = pending.entity.get() ?: return
        val liveAttributes = pending.attributes.get() ?: return
        completeListenNowPrime(
            entity = liveEntity,
            mediaId = pending.mediaId,
            kind = pending.kind,
            attributes = liveAttributes,
            entityType = pending.entityType,
            originalCacheHit = null,
            originalApplied = false,
        )
    }

    private fun completeListenNowPrime(
        entity: Any,
        mediaId: String,
        kind: InAppLibraryEntityKind,
        attributes: Any,
        entityType: LocalizedEntityType,
        originalCacheHit: Alias?,
        originalApplied: Boolean,
    ) {
        val previousAlias = host.effectiveAlias(mediaId)
        host.enrichLibraryEntity(mediaId, entity, kind, attributes)
        enrichedListenNowEntities[entity] = mediaId

        val localizedCacheHit = metadataStore.hasConfiguredMetadata(mediaId)
        val originalCacheProbeDue = host.isRestoreOriginalMetadataEnabled() &&
            !metadataStore.hasOriginalMetadata(mediaId) &&
            host.shouldRetryOriginalMetadataCacheProbe(mediaId)
        val resolvedOriginalHit = originalCacheHit ?: if (originalCacheProbeDue) {
            catalogResolver.cachedOriginalEntity(
                mediaId = mediaId,
                entityType = entityType,
                lookupIds = metadataStore.lookupIds(mediaId),
            )?.also { alias ->
                metadataStore.clearOriginalPending(mediaId)
                host.rememberOriginalMetadataOverride(
                    mediaId = mediaId,
                    alias = alias,
                    confirmed = true,
                )
                alias.language.takeIf(String::isNotBlank)?.let { language ->
                    host.rememberOriginalLanguageForArtist(mediaId, language)
                }
            }
        } else {
            null
        }
        if (originalCacheProbeDue && resolvedOriginalHit == null) {
            // A populated SQLite cache may not be in the bounded in-memory warm set. Probe it
            // before the localized request so a late original result cannot be stranded behind a
            // slow or deduplicated localized callback.
            host.resolveCachedOriginalEntityForInApp(
                mediaId = mediaId,
                entityType = entityType,
                preBind = true,
                priority = RequestPriority.VISIBLE,
            )
        }
        val alias = host.effectiveAlias(mediaId)
        val appliedOriginal = originalApplied || resolvedOriginalHit?.let {
            host.applyAliasToLibraryEntity(entity, kind, it)
        } == true
        if (alias != null && alias != previousAlias) {
            host.applyAliasToLibraryEntity(entity, kind, alias)
            refreshDataBindings(mediaId, alias)
        }
        val cacheMiss = host.shouldRequestOverride(mediaId)
        if (cacheMiss || originalCacheProbeDue && resolvedOriginalHit == null) {
            primedListenNowEntities.remove(entity)
        } else {
            primedListenNowEntities[entity] = PrimedListenNowEntity(
                mediaId = mediaId,
                alias = alias,
                restoreOriginal = host.isRestoreOriginalMetadataEnabled(),
            )
        }
        if (cacheMiss) {
            // 主页先覆盖设定地区，原地区结果随后按优先级补回，避免空缓存阻塞首屏。
            host.markMetadataVisible(listOf(mediaId))
            host.scheduleMetadataResolution(
                mediaIds = listOf(mediaId),
                priority = RequestPriority.VISIBLE,
                originalResolutionMode = InAppOriginalResolutionMode.AFTER_LOCALIZED,
            )
            if (AppleProviderEnvironment.diagnosticsEnabled && metadataDiagnosticGate.shouldLog(
                    key = "listen_now_metadata_resolution_dispatched/$mediaId",
                    signature = "$kind/VISIBLE/AFTER_LOCALIZED",
                    nowMs = SystemClock.uptimeMillis(),
                )
            ) {
                ProviderLogger.info(
                    "Apple Music 元数据链路: seq=${host.nextMetadataTraceSequence()}, " +
                        "event=listen_now_metadata_resolution_dispatched, " +
                        "contentId=$mediaId, kind=$kind, priority=VISIBLE, " +
                        "originalResolutionMode=AFTER_LOCALIZED"
                )
            }
        }
        if (AppleProviderEnvironment.diagnosticsEnabled && metadataDiagnosticGate.shouldLog(
                key = "listen_now_metadata_primed/$mediaId",
                signature = "$kind/$entityType/$localizedCacheHit/${resolvedOriginalHit != null}/" +
                    "$originalCacheProbeDue/$appliedOriginal/$cacheMiss/${alias?.hashCode()}",
                nowMs = SystemClock.uptimeMillis(),
            )
        ) {
            host.logMetadataIdentity(
                event = "listen_now_metadata_primed",
                details = "contentId=$mediaId, kind=$kind, entityType=$entityType, " +
                    "localizedCacheHit=$localizedCacheHit, " +
                    "originalCacheHit=${resolvedOriginalHit != null}, " +
                    "originalCacheProbeDue=$originalCacheProbeDue, " +
                    "originalApplied=$appliedOriginal, " +
                    "cacheMiss=$cacheMiss, request=$cacheMiss, " +
                    "effectivePresent=${alias != null}, " +
                    "effectiveTitleLength=${alias?.title?.length ?: 0}, " +
                    "effectiveArtistLength=${alias?.artist?.length ?: 0}, " +
                    "effectiveAlbumLength=${alias?.album?.length ?: 0}",
            )
        }
    }

    private fun recordInAppListenNowModelBuildState(
        model: Any,
        entity: Any,
        liveData: Any,
        builderKey: InAppListenNowArtworkContinuityKey?,
    ) {
        val directMediaId = primedListenNowEntities[entity]?.mediaId
            ?: if (nonCatalogListenNowEntities[entity] == true) {
                null
            } else {
                host.mediaApiEntityCatalogId(entity)
            }
        val state = InAppListenNowModelBuildState(
            entity = WeakReference(entity),
            liveData = WeakReference(liveData),
            builderKey = builderKey,
            initialCatalogId = directMediaId,
            builtAlias = directMediaId?.let { mediaId ->
                host.effectiveAlias(mediaId)?.let { alias ->
                    AppliedMetadataAlias(mediaId, alias)
                }
            },
        )
        inAppListenNowModelBuildStates[model] = state
        inAppListenNowModelBuildStatesByLiveData[liveData] = state
    }

    /**
     * Listen Now's standard card copies MediaEntity text into its Epoxy model before binding.
     * The model has no observable metadata source, so a later catalog result must update the
     * already-bound DataBinding directly. This hook is kept on the profiled bound-listener
     * callback so recycled cards can be re-associated with their current MediaEntity.
     */
    fun installMetadataBindingHooks() {
        runCatching {
            val resolvedOnModelBound = runtime.hookResolver.resolveMethod(
                AppleMusicHookPoint.LISTEN_NOW_BOUND_LISTENER
            )
            val resolvedModel = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MODEL
            )
            val modelClass = resolvedModel.clazz
            val modelTextSpecs = buildListenNowTextFieldSpecs(resolvedModel)
            val mediaEntityClass = runtime.hookResolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MEDIA_ENTITY
            ).clazz
            val onModelBoundMethod = resolvedOnModelBound.method
            runtime.hookRegistrar.installHook(onModelBoundMethod, before = { chain ->
                listenNowDataBindingArgument(chain.args.getOrNull(1))?.let { binding ->
                    beginInAppListenNowDataBindingBind(binding)
                }
            }, after = { chain, _ ->
                val model = chain.args.firstOrNull()
                    ?.takeIf(modelClass::isInstance)
                    ?: return@installHook
                val listener = chain.thisObject ?: return@installHook
                val entity = fieldValueByType(listener, mediaEntityClass)
                    ?: return@installHook
                val binding = listenNowDataBindingArgument(chain.args.getOrNull(1))
                    ?: return@installHook
                val buildState = inAppListenNowModelBuildStates[model]
                buildState?.boundBinding = InAppListenNowBoundBinding(
                    binding = WeakReference(binding),
                    bindGeneration = host.dataBindingGeneration(binding),
                )
                val mediaId = primedListenNowEntities[entity]?.mediaId
                    ?: buildState?.catalogId
                    ?: if (nonCatalogListenNowEntities[entity] == true) {
                        null
                    } else {
                        host.mediaApiEntityCatalogId(entity)
                    }
                if (mediaId == null) {
                    applyListenNowModelTextTransformFallback(
                        model = model,
                        binding = binding,
                        fieldSpecs = modelTextSpecs,
                        skipTitleAndSubtitle = false,
                    )
                    return@installHook
                }
                host.captureDataBinding(binding)
                host.registerDataBinding(mediaId, binding)
                registerInAppListenNowDataBinding(mediaId, binding)
                prioritizeDeferredListenNowPrime(mediaId)
                val alias = host.effectiveAlias(mediaId)
                if (alias == null) {
                    applyListenNowModelTextTransformFallback(
                        model = model,
                        binding = binding,
                        fieldSpecs = modelTextSpecs,
                        skipTitleAndSubtitle = false,
                    )
                    return@installHook
                }
                val appliedAlias = AppliedMetadataAlias(mediaId, alias)
                if (
                    buildState?.catalogId == mediaId &&
                    buildState.builtAlias == appliedAlias
                ) {
                    val values = host.aliasValues(mediaId, alias, binding)
                    val renderedTexts = host.renderedTexts(binding)
                    if (
                        renderedTexts.isEmpty() ||
                        dataBindingAliasAlreadyRendered(
                            expectedTitle = values.title,
                            expectedSubtitle = values.subtitle,
                            renderedTexts = renderedTexts,
                        )
                    ) {
                        // The builder wrote the alias before model creation. Keep the fast path
                        // only while the bound views do not prove that Apple restored old text.
                        host.rememberAppliedAlias(binding, appliedAlias)
                        return@installHook
                    }
                }
                refreshDataBindings(mediaId, alias)
                if (AppleProviderEnvironment.diagnosticsEnabled) {
                    host.logMetadataIdentity(
                        event = "listen_now_metadata_binding_refresh",
                        details = "contentId=$mediaId, model=${model.javaClass.name}, " +
                            "binding=${binding.javaClass.name}@" +
                            "${System.identityHashCode(binding)}, " +
                            "buildAlias=${buildState?.builtAlias?.title}/" +
                            "${buildState?.builtAlias?.artist}, " +
                            "effective=${alias.title}/${alias.artist}/${alias.album}",
                    )
                }
            })
            ProviderLogger.info(
                "Apple Music 主页 Listen Now 文字绑定 Hook 已安装: " +
                    "bound=${onModelBoundMethod.name}/${onModelBoundMethod.parameterCount}, " +
                    "fallback=${resolvedOnModelBound.compatibilityFallback}"
            )
        }.onFailure {
            ProviderLogger.error("Apple Music 主页 Listen Now 文字绑定 Hook 安装失败", it)
        }
        installExtraListenNowBindingHooks(mediaEntityClassOrNull = runCatching {
            runtime.hookResolver.resolveClass(AppleMusicHookPoint.LISTEN_NOW_MEDIA_ENTITY).clazz
        }.getOrNull())
        installListenNowSectionHeaderHooks()
    }

    private fun installExtraListenNowBindingHooks(mediaEntityClassOrNull: Class<*>?) {
        runCatching {
            val resolver = runtime.hookResolver
            val exactListeners = AppleMusicHookProfiles.exactTargets(
                resolver.version,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_BOUND_LISTENERS,
            )
            val exactModels = AppleMusicHookProfiles.exactTargets(
                resolver.version,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_MODELS,
            )
            // 仅在存在精确档案目标时安装，避免未建档的未来高版本（resolver.profile == null）借用混淆名。
            if (exactListeners.isEmpty() || exactModels.isEmpty()) return
            val mediaEntityClass = mediaEntityClassOrNull ?: resolver.resolveClass(
                AppleMusicHookPoint.LISTEN_NOW_MEDIA_ENTITY
            ).clazz
            val resolvedListeners = resolver.resolveClasses(
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_BOUND_LISTENERS
            ).filterNot { it.compatibilityFallback }
            val resolvedModels = resolver.resolveClasses(
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_MODELS
            ).filterNot { it.compatibilityFallback }
            if (resolvedListeners.isEmpty() || resolvedModels.isEmpty()) return

            val modelSpecsByClass = resolvedModels.associate { resolved ->
                resolved.clazz to buildListenNowTextFieldSpecs(resolved)
            }
            val listenersByClassName = resolvedListeners.associateBy { it.target.className }
            var installedCount = 0
            exactListeners.forEach { target ->
                val resolvedListener = listenersByClassName[target.className] ?: return@forEach
                val onModelBoundMethod = findUniqueProfiledMethod(resolvedListener.clazz, target)
                    ?: return@forEach
                val mediaEntityField = generateSequence(resolvedListener.clazz) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }
                    .firstOrNull { field -> mediaEntityClass.isAssignableFrom(field.type) }
                    ?.apply { isAccessible = true }
                    ?: return@forEach
                runtime.hookRegistrar.installHook(
                    onModelBoundMethod,
                    before = { chain ->
                        listenNowDataBindingArgument(chain.args.getOrNull(1))?.let { binding ->
                            beginInAppListenNowDataBindingBind(binding)
                        }
                    },
                    after = { chain, _ ->
                        val model = chain.args.firstOrNull() ?: return@installHook
                        val modelEntry = modelSpecsByClass.entries.firstOrNull { (clazz, _) ->
                            clazz.isInstance(model)
                        } ?: return@installHook
                        val listener = chain.thisObject ?: return@installHook
                        val entity = runCatching { mediaEntityField.get(listener) }.getOrNull()
                            ?: return@installHook
                        val binding = listenNowDataBindingArgument(chain.args.getOrNull(1))
                            ?: return@installHook

                        var scheduledCatalogAlias = false
                        if (resolveListenNowEntityKind(entity) != null) {
                            primeInAppListenNowMetadata(entity, immediateFullPrime = true)
                            val mediaId = primedListenNowEntities[entity]?.mediaId
                                ?: host.mediaApiEntityCatalogId(entity)
                            if (mediaId != null) {
                                host.captureDataBinding(binding)
                                host.registerDataBinding(mediaId, binding)
                                registerInAppListenNowDataBinding(mediaId, binding)
                                val alias = host.effectiveAlias(mediaId)
                                if (alias != null) {
                                    scheduledCatalogAlias = true
                                    val appliedAlias = AppliedMetadataAlias(mediaId, alias)
                                    val values = host.aliasValues(mediaId, alias, binding)
                                    val renderedTexts = host.renderedTexts(binding)
                                    if (
                                        renderedTexts.isNotEmpty() &&
                                        dataBindingAliasAlreadyRendered(
                                            expectedTitle = values.title,
                                            expectedSubtitle = values.subtitle,
                                            renderedTexts = renderedTexts,
                                        )
                                    ) {
                                        host.rememberAppliedAlias(binding, appliedAlias)
                                    } else {
                                        refreshDataBindings(mediaId, alias)
                                    }
                                }
                            }
                        }

                        val simplifiedCount = applyListenNowModelTextTransformFallback(
                            model = model,
                            binding = binding,
                            fieldSpecs = modelEntry.value,
                            skipTitleAndSubtitle = scheduledCatalogAlias,
                        )

                        if (AppleProviderEnvironment.diagnosticsEnabled && metadataDiagnosticGate.shouldLog(
                                key = "listen_now_extra_bound/${model.javaClass.name}",
                                signature = "$scheduledCatalogAlias/$simplifiedCount",
                                nowMs = SystemClock.uptimeMillis(),
                            )
                        ) {
                            host.logMetadataIdentity(
                                event = "listen_now_extra_bound",
                                details = "listener=${resolvedListener.clazz.name}, " +
                                    "model=${model.javaClass.name}, " +
                                    "scheduledCatalogAlias=$scheduledCatalogAlias, " +
                                    "simplifiedFields=$simplifiedCount",
                            )
                        }
                    },
                )
                installedCount += 1
            }
            ProviderLogger.info(
                "Apple Music 主页 Listen Now 扩展卡片 Hook 已安装: " +
                    "listeners=$installedCount/${exactListeners.size}, models=${modelSpecsByClass.size}"
            )
        }.onFailure {
            ProviderLogger.error("Apple Music 主页 Listen Now 扩展卡片 Hook 安装失败", it)
        }
    }

    private fun installListenNowSectionHeaderHooks() {
        runCatching {
            val resolver = runtime.hookResolver
            val exactTargets = AppleMusicHookProfiles.exactTargets(
                resolver.version,
                AppleMusicHookPoint.LISTEN_NOW_SECTION_HEADER_MODEL,
            )
            // 仅在存在精确档案目标时安装，避免未建档的未来高版本借用混淆类名与单字母字段名。
            if (exactTargets.isEmpty()) return
            val resolvedClasses = resolver.resolveClasses(
                AppleMusicHookPoint.LISTEN_NOW_SECTION_HEADER_MODEL
            ).filterNot { it.compatibilityFallback }
            if (resolvedClasses.isEmpty()) return
            val classesByName = resolvedClasses.associateBy { it.target.className }
            var installedCount = 0
            exactTargets.forEach { target ->
                val resolvedClass = classesByName[target.className] ?: return@forEach
                val method = findUniqueProfiledMethod(resolvedClass.clazz, target) ?: return@forEach
                val titleField = target.runtimeMemberNameOrNull(
                    AppleMusicRuntimeMember.LISTEN_NOW_HEADER_TITLE_FIELD
                )?.let { findHierarchyFieldByName(resolvedClass.clazz, it) }
                val subtitleField = target.runtimeMemberNameOrNull(
                    AppleMusicRuntimeMember.LISTEN_NOW_HEADER_SUBTITLE_FIELD
                )?.let { findHierarchyFieldByName(resolvedClass.clazz, it) }
                if (titleField == null && subtitleField == null) return@forEach
                val isDiffBind = target.parameterCount == 2
                val bindingArgIndex = if (isDiffBind) 1 else 0
                runtime.hookRegistrar.installHook(
                    method,
                    after = { chain, _ ->
                        if (!AppleLyricTextTransform.isTransformEnabled()) return@installHook
                        val model = chain.thisObject
                            ?.takeIf(resolvedClass.clazz::isInstance)
                            ?: return@installHook
                        // Diff-bind H(prevModel, binding) 在 prevModel 非同类时会直接转调 I(binding)
                        if (isDiffBind && chain.args.getOrNull(0)?.let(resolvedClass.clazz::isInstance) != true) {
                            return@installHook
                        }
                        val binding = listenNowDataBindingArgument(chain.args.getOrNull(bindingArgIndex))
                            ?: return@installHook
                        val transformedTitle = titleField?.let { field ->
                            val rawTitle = runCatching { field.get(model) as? CharSequence }.getOrNull()
                            transformListenNowSectionHeaderTitle(rawTitle, AppleLyricTextTransform::transform)
                        }
                        val transformedSubtitle = subtitleField?.let { field ->
                            val rawSubtitle = runCatching { field.get(model) as? String }.getOrNull()
                            transformListenNowSectionHeaderSubtitle(rawSubtitle, AppleLyricTextTransform::transform)
                        }
                        if (transformedTitle == null && transformedSubtitle == null) return@installHook
                        // kd5（DataBindingEpoxyModel）在调用 H/I 后会紧接着执行 binding.n()（executePendingBindings），
                        // 此处只需写入 DataBinding 变量即可，无需重复执行 executePendingDataBindings。
                        var appliedAny = false
                        if (transformedTitle != null && host.applyTextVariable(binding, "title", transformedTitle)) {
                            appliedAny = true
                        }
                        if (transformedSubtitle != null && host.applyTextVariable(binding, "subtitle", transformedSubtitle)) {
                            appliedAny = true
                        }
                        if (AppleProviderEnvironment.diagnosticsEnabled && metadataDiagnosticGate.shouldLog(
                                key = "listen_now_section_header/${method.name}",
                                signature = "${transformedTitle != null}/${transformedSubtitle != null}/$appliedAny",
                                nowMs = SystemClock.uptimeMillis(),
                            )
                        ) {
                            host.logMetadataIdentity(
                                event = "listen_now_section_header_transformed",
                                details = "model=${resolvedClass.clazz.name}#${method.name}, " +
                                    "titleUpdated=${transformedTitle != null}, " +
                                    "subtitleUpdated=${transformedSubtitle != null}, applied=$appliedAny",
                            )
                        }
                    },
                )
                installedCount += 1
            }
            ProviderLogger.info(
                "Apple Music 主页 Listen Now 分区标题头 Hook 已安装: " +
                    "methods=$installedCount/${exactTargets.size}"
            )
        }.onFailure {
            ProviderLogger.error("Apple Music 主页 Listen Now 分区标题头 Hook 安装失败", it)
        }
    }

    private fun buildListenNowTextFieldSpecs(
        resolved: ResolvedAppleMusicHookClass,
    ): List<ExtraListenNowTextFieldSpec> {
        val modelMemberToBrName = listOf(
            AppleMusicRuntimeMember.LISTEN_NOW_MODEL_TITLE_FIELD to "title",
            AppleMusicRuntimeMember.LISTEN_NOW_MODEL_SUBTITLE_FIELD to "subtitle",
            AppleMusicRuntimeMember.LISTEN_NOW_MODEL_SUBTITLE2_FIELD to "subtitle2",
            AppleMusicRuntimeMember.LISTEN_NOW_MODEL_EXPLANATION_FIELD to "explanation",
            AppleMusicRuntimeMember.LISTEN_NOW_MODEL_NOTES_FIELD to "notes",
            AppleMusicRuntimeMember.LISTEN_NOW_MODEL_DESCRIPTION_FIELD to "description",
        )
        return modelMemberToBrName.mapNotNull { (member, brName) ->
            val fieldName = resolved.target.runtimeMemberNameOrNull(member) ?: return@mapNotNull null
            val field = findHierarchyFieldByName(resolved.clazz, fieldName) ?: return@mapNotNull null
            ExtraListenNowTextFieldSpec(brVariableName = brName, field = field)
        }
    }

    private fun applyListenNowModelTextTransformFallback(
        model: Any,
        binding: Any,
        fieldSpecs: List<ExtraListenNowTextFieldSpec>,
        skipTitleAndSubtitle: Boolean,
    ): Int {
        if (fieldSpecs.isEmpty() || !AppleLyricTextTransform.isTransformEnabled()) return 0
        val updates = collectListenNowModelTextTransforms(
            model = model,
            fieldSpecs = fieldSpecs,
            skipTitleAndSubtitle = skipTitleAndSubtitle,
            transform = AppleLyricTextTransform::transform,
        )
        if (updates.isEmpty()) return 0
        var appliedCount = 0
        updates.forEach { (brName, transformed) ->
            if (host.applyTextVariable(binding, brName, transformed)) {
                appliedCount += 1
            }
        }
        if (appliedCount > 0) {
            host.executePendingDataBindings(binding)
        }
        return appliedCount
    }

    private fun findHierarchyFieldByName(clazz: Class<*>, fieldName: String): Field? =
        AppleReflection.hierarchyFields(clazz)
            .firstOrNull { it.name == fieldName }
            ?.apply { isAccessible = true }

    private fun listenNowDataBindingArgument(argument: Any?): Any? =
        argument
            ?.takeIf { candidate ->
                host.isDataBindingInstance(candidate)
            }
            // Older profiles may still pass an Epoxy holder instead of ViewDataBinding.
            ?: host.dataBindingFromHolder(argument)

    private fun beginInAppListenNowDataBindingBind(binding: Any) {
        host.beginDataBindingModelBind(binding)
        synchronized(inAppListenNowDataBindingPendingRefreshes) {
            inAppListenNowDataBindingPendingRefreshes.remove(binding)
        }
        host.clearDataBindingMediaId(binding)
        inAppListenNowDataBindingMediaIds.remove(binding)
    }

    private fun registerInAppListenNowDataBinding(
        mediaId: String,
        binding: Any,
    ) {
        inAppListenNowDataBindingMediaIds[binding] = mediaId
        val refs = inAppListenNowDataBindingRefs.computeIfAbsent(mediaId) {
            ConcurrentLinkedQueue()
        }
        var registered = false
        refs.forEach { ref ->
            val target = ref.get()
            if (target == null) {
                refs.remove(ref)
            } else if (target === binding) {
                registered = true
            }
        }
        if (!registered) refs.add(WeakReference(binding))
    }

    internal fun resolveInAppListenNowCatalogIdentity(
        liveData: Any,
        delegateKey: InAppListenNowArtworkContinuityKey?,
    ) {
        val state = inAppListenNowModelBuildStatesByLiveData[liveData] ?: return
        val mediaId = listenNowCatalogIdForExactCard(
            builderLiveData = state.liveData.get(),
            delegateLiveData = liveData,
            builderKey = state.builderKey,
            delegateKey = delegateKey,
        ) ?: return
        if (!state.assignCatalogId(mediaId)) return
        if (AppleProviderEnvironment.diagnosticsEnabled) {
            host.logMetadataIdentity(
                event = "listen_now_catalog_identity_mapped",
                details = "localId=${state.builderKey?.id}, contentId=$mediaId, " +
                    "liveData=${objectIdentity(liveData)}, " +
                    "persistentId=${state.builderKey?.persistentId}, " +
                    "contentType=${state.builderKey?.contentType}",
            )
        }
        runtime.mainHandler.post {
            if (inAppListenNowModelBuildStatesByLiveData[liveData] !== state ||
                state.catalogId != mediaId
            ) return@post
            state.entity.get()?.let { entity ->
                primeInAppListenNowMetadata(
                    entity = entity,
                    resolvedCatalogId = mediaId,
                    immediateFullPrime = true,
                )
            }
            registerResolvedInAppListenNowBinding(state, mediaId)
        }
    }

    private fun registerResolvedInAppListenNowBinding(
        state: InAppListenNowModelBuildState,
        mediaId: String,
    ) {
        val bound = state.boundBinding ?: return
        val binding = bound.binding.get() ?: return
        if (host.dataBindingGeneration(binding) != bound.bindGeneration) return
        host.captureDataBinding(binding)
        host.registerDataBinding(mediaId, binding)
        registerInAppListenNowDataBinding(mediaId, binding)
        host.effectiveAlias(mediaId)?.let { alias ->
            refreshDataBindings(mediaId, alias)
        }
    }

    fun refreshDataBindings(
        mediaId: String,
        alias: Alias,
    ): Int {
        val refs = inAppListenNowDataBindingRefs[mediaId] ?: return 0
        val appliedAlias = AppliedMetadataAlias(mediaId, alias)
        var scheduledTargets = 0
        refs.forEach { ref ->
            val binding = ref.get()
            if (binding == null) {
                refs.remove(ref)
                return@forEach
            }
            if (inAppListenNowDataBindingMediaIds[binding] != mediaId) {
                refs.remove(ref)
                return@forEach
            }
            val previousAppliedAlias = host.appliedAlias(binding)
            if (previousAppliedAlias == appliedAlias) {
                val values = host.aliasValues(mediaId, alias, binding)
                val renderedTexts = host.renderedTexts(binding)
                if (!shouldRefreshListenNowDataBindingAlias(
                        appliedAlias = previousAppliedAlias,
                        requestedAlias = appliedAlias,
                        expectedTitle = values.title,
                        expectedSubtitle = values.subtitle,
                        renderedTexts = renderedTexts,
                    )
                ) {
                    return@forEach
                }
                if (AppleProviderEnvironment.diagnosticsEnabled) {
                    host.logMetadataIdentity(
                        event = "listen_now_binding_text_stale",
                        details = "contentId=$mediaId, binding=${binding.javaClass.name}@" +
                            "${System.identityHashCode(binding)}, " +
                            "expected=${values.title}/${values.subtitle}, rendered=$renderedTexts",
                    )
                }
            }
            val bindGeneration = host.dataBindingGeneration(binding)
            val pending = PendingDataBindingRefresh(
                mediaId = mediaId,
                alias = appliedAlias,
                bindGeneration = bindGeneration,
            )
            val shouldPost = synchronized(inAppListenNowDataBindingPendingRefreshes) {
                val current = inAppListenNowDataBindingPendingRefreshes[binding]
                if (current == pending) {
                    false
                } else {
                    inAppListenNowDataBindingPendingRefreshes[binding] = pending
                    true
                }
            }
            if (!shouldPost) return@forEach
            scheduledTargets += 1
            runtime.mainHandler.post {
                if (inAppListenNowDataBindingPendingRefreshes[binding] != pending) {
                    return@post
                }
                fun clearPending() {
                    synchronized(inAppListenNowDataBindingPendingRefreshes) {
                        if (inAppListenNowDataBindingPendingRefreshes[binding] == pending) {
                            inAppListenNowDataBindingPendingRefreshes.remove(binding)
                        }
                    }
                }
                if (!isDataBindingRefreshCurrent(
                        currentMediaId = inAppListenNowDataBindingMediaIds[binding],
                        requestedMediaId = mediaId,
                        currentBindGeneration = host.dataBindingGeneration(binding),
                        scheduledBindGeneration = bindGeneration,
                    )
                ) {
                    clearPending()
                    return@post
                }
                runCatching {
                    val values = host.aliasValues(mediaId, alias, binding)
                    val variableResults = host.applyAliasVariables(binding, values)
                    if (
                        dataBindingRefreshStrategy(
                            expectedTitle = values.title,
                            expectedSubtitle = values.subtitle,
                            titleApplied = variableResults.titleApplied,
                            subtitleApplied = variableResults.subtitleApplied,
                        ) == DataBindingRefreshStrategy.FULL_INVALIDATE
                    ) {
                        host.invalidateDataBinding(binding)
                    }
                    host.executePendingDataBindings(binding)
                    host.rememberAppliedAlias(binding, appliedAlias)
                }.onFailure {
                    ProviderLogger.error(
                        "Apple Music 主页 Listen Now 文字绑定刷新失败: " +
                            "id=$mediaId, binding=${binding.javaClass.name}",
                        it,
                    )
                }
                clearPending()
            }
        }
        return scheduledTargets
    }

    private fun inAppListenNowArtworkContinuityKey(
        item: Any,
    ): InAppListenNowArtworkContinuityKey? = inAppListenNowArtworkIdentity(item).key

    fun inAppListenNowArtworkIdentity(
        item: Any,
    ): InAppListenNowArtworkIdentity {
        val target = collectionItemRuntimeTarget
        val id = AppleReflection.callOrNull(
            item,
            target.runtimeMemberName(AppleMusicRuntimeMember.COLLECTION_ITEM_GET_ID_METHOD),
        )?.toString()?.trim().orEmpty()
        val persistentId = (AppleReflection.callOrNull(
            item,
            target.runtimeMemberName(
                AppleMusicRuntimeMember.COLLECTION_ITEM_GET_PERSISTENT_ID_METHOD
            ),
        ) as? Number)?.toLong() ?: 0L
        val contentType = (AppleReflection.callOrNull(
            item,
            target.runtimeMemberName(
                AppleMusicRuntimeMember.COLLECTION_ITEM_GET_CONTENT_TYPE_METHOD
            ),
        ) as? Number)?.toInt() ?: -1
        @Suppress("UNCHECKED_CAST")
        val artworkTokenEntries = (AppleReflection.callOrNull(
            item,
            target.runtimeMemberName(
                AppleMusicRuntimeMember.ARTWORK_GET_ALL_ARTWORK_TOKENS_METHOD
            ),
        ) as? Map<Any?, Any?>)
            .orEmpty()
            .entries
            .mapNotNull { (variant, token) ->
                val normalizedToken = token?.toString()?.trim().orEmpty()
                if (normalizedToken.isEmpty()) null else "$variant=$normalizedToken"
            }
            .sorted()
        val artworkTokens = artworkTokenEntries.joinToString("|")
        val fetchableArtworkToken = AppleReflection.callOrNull(
            item,
            target.runtimeMemberName(
                AppleMusicRuntimeMember.ARTWORK_GET_FETCHABLE_ARTWORK_TOKEN_METHOD
            ),
        )?.toString()?.trim().orEmpty()
        val artworkToken = AppleReflection.callOrNull(
            item,
            target.runtimeMemberName(
                AppleMusicRuntimeMember.ARTWORK_GET_ARTWORK_TOKEN_METHOD
            ),
        )?.toString()?.trim().orEmpty()
        val singularArtworkToken = fetchableArtworkToken.ifEmpty { artworkToken }
        val artworkIdentity = artworkTokens.ifEmpty { singularArtworkToken }
        val key = if (id.isEmpty() || persistentId == 0L || artworkIdentity.isEmpty()) {
            null
        } else {
            InAppListenNowArtworkContinuityKey(
                id = id,
                persistentId = persistentId,
                contentType = contentType,
                artworkIdentity = artworkIdentity,
            )
        }
        return InAppListenNowArtworkIdentity(
            id = id,
            persistentId = persistentId,
            contentType = contentType,
            allArtworkTokenCount = artworkTokenEntries.size,
            allArtworkIdentity = artworkTokens,
            fetchableArtworkToken = fetchableArtworkToken,
            artworkToken = artworkToken,
            selectedArtworkIdentity = artworkIdentity,
            key = key,
        )
    }

    fun debugInAppListenNowArtworkIdentity(
        identity: InAppListenNowArtworkIdentity,
    ): String =
        "contentId=${identity.id.ifEmpty { "none" }}, " +
            "persistentId=${identity.persistentId}, contentType=${identity.contentType}, " +
            "allTokenCount=${identity.allArtworkTokenCount}, " +
            "allTokenHash=${identity.allArtworkIdentity.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "fetchableTokenHash=" +
            "${identity.fetchableArtworkToken.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "artworkTokenHash=${identity.artworkToken.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "selectedArtworkHash=" +
            "${identity.selectedArtworkIdentity.takeIf(String::isNotEmpty)?.hashCode()}, " +
            "keyValid=${identity.key != null}"

    internal fun putInAppListenNowArtworkContinuity(
        key: InAppListenNowArtworkContinuityKey,
        urls: Collection<String>,
    ): Boolean {
        val normalizedUrls = urls.map(String::trim).filter(String::isNotEmpty).distinct()
        if (normalizedUrls.isEmpty()) return false
        val now = SystemClock.uptimeMillis()
        synchronized(inAppListenNowArtworkContinuityCache) {
            val existing = inAppListenNowArtworkContinuityCache[key]
            if (
                existing != null &&
                existing.urls == normalizedUrls &&
                now - existing.capturedAtUptimeMillis < LISTEN_NOW_ARTWORK_CONTINUITY_TTL_MS / 2
            ) {
                return false
            }
            inAppListenNowArtworkContinuityCache[key] = InAppArtworkContinuityEntry(
                urls = normalizedUrls,
                capturedAtUptimeMillis = now,
            )
            return true
        }
    }

}
