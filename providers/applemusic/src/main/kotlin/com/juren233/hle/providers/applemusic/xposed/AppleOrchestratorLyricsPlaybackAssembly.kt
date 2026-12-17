/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import com.juren233.hyperlyricsenhanced.contract.AppleSourceSwitchPerformanceDiagnostics

import android.annotation.SuppressLint
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.SharedPreferences
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.content.Intent
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.graphics.Rect
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.text.style.TypefaceSpan
import android.util.Log
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import com.juren233.hyperlyricsenhanced.contract.AppleMusicPreferenceKeys
import com.juren233.hyperlyricsenhanced.common.lyric.AppleOriginalMetadataPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.AppleLyricsBlurPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.ApplePronunciationVisibilityPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.AppleSystemFontWeightPolicy
import com.juren233.hyperlyricsenhanced.common.lyric.RomanizationPolicy
import com.juren233.hyperlyricsenhanced.lyric.model.Song as LocalSong
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderCall
import com.juren233.hle.providers.applemusic.xposed.util.extensions.ScreenStateMonitor
import com.juren233.hle.providers.applemusic.xposed.util.extensions.inflate
import com.juren233.hle.providers.applemusic.xposed.util.extensions.json
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleContentLocalizationHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleDebugNetworkHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleAtmosVolumeDiagnostics
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleFrameworkMetadataHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.ApplePlaybackHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.FunctionalAppleMusicHookModule
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleOnlineSourceMenuHooks
import com.juren233.hle.providers.applemusic.xposed.metadata.AppleAnimatedArtworkCatalogBackend
import com.juren233.hle.providers.applemusic.xposed.metadata.AppleAnimatedArtworkCoordinator
import com.juren233.hle.providers.applemusic.xposed.metadata.AppleEditorialVideoSelector
import com.juren233.hle.providers.applemusic.xposed.metadata.CatalogEditorialVideoExtraction
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalReentryGuard
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalStack
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import io.github.proify.lyricon.provider.ConnectionListener
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.provider.ProviderConstants
import io.github.proify.lyricon.provider.ProviderLogo
import io.github.proify.lyricon.provider.RemotePlayer
import kotlinx.serialization.decodeFromString
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.io.File
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * R6 歌词/播放组装群。
 *
 * 持有歌词补充、播放事件、在线来源菜单与远程播放器初始化所需的组件。
 * 跨领域引用（元数据表面组装群）通过 [inAppMetadata] 延迟 provider 在调用期解析，
 * 与迁移前的 lambda 解析时机一致，不做构造期快照。
 */
internal class AppleOrchestratorLyricsPlaybackAssembly(
    private val runtime: AppleMusicProviderRuntime,
    private val catalogLanguage: AppleOrchestratorCatalogLanguageAssembly,
    private val metadataOverrideStore: AppleMetadataOverrideStore,
    private val inAppMetadataRegistry: AppleInAppMetadataRegistry,
    private val inAppMetadataProvider: () -> AppleOrchestratorInAppMetadataAssembly,
) {
    internal lateinit var playbackMetadataCoordinator: ApplePlaybackMetadataCoordinator
        private set
    internal lateinit var debugNetworkHooks: AppleDebugNetworkHooks
        private set
    internal lateinit var lyricsHooks: AppleLyricsSupplementHooks
        private set
    internal lateinit var missingLyricsHooks: AppleMissingLyricsHooks
        private set
    internal lateinit var onlineSourceMenuHooks: AppleOnlineSourceMenuHooks
        private set
    internal lateinit var playbackHooks: ApplePlaybackHooks
        private set
    internal lateinit var atmosphereVolumeDiagnostics: AppleAtmosVolumeDiagnostics
        private set
    internal lateinit var playbackMetadataHooks: ApplePlaybackMetadataHooks
        private set
    internal var directPlayer: AppleDirectPlayer? = null
        private set
    internal lateinit var lyricRequester: LyricRequester
        private set
    internal lateinit var animatedArtworkCoordinator: AppleAnimatedArtworkCoordinator
        private set
    private var networkAutoSkipPreferenceListener:
        SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun inAppMetadata(): AppleOrchestratorInAppMetadataAssembly = inAppMetadataProvider()

    fun assemble() {
        PreferencesMonitor.initialize(runtime.application, runtime.hookResolver)
        PreferencesMonitor.listener = object : PreferencesMonitor.Listener {
            override fun onTranslationSelectedChanged(selected: Boolean) {
                playbackHooks.setDisplayTranslation(selected)
                lyricsHooks.refreshAppleLyricsSupplementPresentation(syncDisplayFlags = true)
            }

            override fun onPronunciationSelectedChanged(selected: Boolean) {
                lyricsHooks.refreshAppleLyricsSupplementPresentation(syncDisplayFlags = true)
            }
        }
        animatedArtworkCoordinator = AppleAnimatedArtworkCoordinator(
            backend = object : AppleAnimatedArtworkCatalogBackend {
                override fun querySongEditorialVideos(
                    songId: String,
                    onResult: (CatalogEditorialVideoExtraction?) -> Unit,
                ) {
                    val catalogTarget = runtime.hookResolver.resolveClass(
                        AppleMusicHookPoint.MEDIA_API_REPOSITORY_HOLDER_CLASS,
                    ).target
                    val queryParams = linkedMapOf(
                        "ids" to songId,
                        "platform" to "android",
                        "include[songs]" to "albums",
                        "fields[albums]" to "editorialVideo",
                        "fields[songs]" to "editorialVideo",
                    )
                    catalogLanguage.internalCatalogResolver.queryResponse(
                        storefront = null,
                        language = null,
                        description = "standby_animated_artwork:$songId",
                        path = "songs",
                        queryParams = queryParams,
                    ) { response ->
                        val extracted = AppleEditorialVideoSelector.extractFromCatalogResponse(
                            response = response,
                            targetSongId = songId,
                            responseDataMethodName = catalogTarget.runtimeMemberNameOrNull(
                                AppleMusicRuntimeMember.CATALOG_RESPONSE_DATA_METHOD,
                            ) ?: "getData",
                            entityIdMethodName = catalogTarget.runtimeMemberNameOrNull(
                                AppleMusicRuntimeMember.CATALOG_ENTITY_ID_METHOD,
                            ) ?: "getId",
                            entityRelationshipsMethodName = catalogTarget.runtimeMemberNameOrNull(
                                AppleMusicRuntimeMember.CATALOG_ENTITY_RELATIONSHIPS_METHOD,
                            ) ?: "getRelationships",
                            relationshipEntitiesMethodName = catalogTarget.runtimeMemberNameOrNull(
                                AppleMusicRuntimeMember.CATALOG_RELATIONSHIP_ENTITIES_METHOD,
                            ) ?: "getEntities",
                            entityEditorialVideosMethodName = catalogTarget.runtimeMemberNameOrNull(
                                AppleMusicRuntimeMember.CATALOG_ENTITY_EDITORIAL_VIDEOS_METHOD,
                            ) ?: "getEditorialVideos",
                        )
                        onResult(extracted)
                    }
                }
            },
            sendControlFrame = PlaybackManager::sendControlFrame,
            isEnabled = {
                val prefs = catalogLanguage.contentUiLanguagePrefs
                val style = prefs?.getInt(
                    AppleMusicPreferenceKeys.KEY_HOOK_LOCK_SCREEN_AOD_STYLE,
                    AppleMusicPreferenceKeys.DEFAULT_HOOK_LOCK_SCREEN_AOD_STYLE,
                ) ?: AppleMusicPreferenceKeys.DEFAULT_HOOK_LOCK_SCREEN_AOD_STYLE
                val animatedCoverMode = prefs?.getInt(
                    AppleMusicPreferenceKeys.KEY_HOOK_LOCK_SCREEN_AOD_STANDBY_ANIMATED_COVER,
                    AppleMusicPreferenceKeys.DEFAULT_HOOK_LOCK_SCREEN_AOD_STANDBY_ANIMATED_COVER,
                ) ?: AppleMusicPreferenceKeys.DEFAULT_HOOK_LOCK_SCREEN_AOD_STANDBY_ANIMATED_COVER
                style == AppleMusicPreferenceKeys.LOCK_SCREEN_AOD_STYLE_STANDBY &&
                    animatedCoverMode != AppleMusicPreferenceKeys.AOD_STANDBY_ANIMATED_COVER_OFF
            },
            editorialVideosMethodName = {
                runtime.hookResolver.resolveClass(
                    AppleMusicHookPoint.LOCAL_MEDIA_PLAYER_CONTROLLER_STATE,
                ).target.runtimeMemberNameOrNull(
                    AppleMusicRuntimeMember.PLAYBACK_MEDIA_ITEM_EDITORIAL_VIDEOS_METHOD,
                ) ?: "getEditorialVideos"
            },
            albumIdMethodName = {
                runtime.hookResolver.resolveClass(
                    AppleMusicHookPoint.LOCAL_MEDIA_PLAYER_CONTROLLER_STATE,
                ).target.runtimeMemberNameOrNull(
                    AppleMusicRuntimeMember.PLAYBACK_MEDIA_ITEM_ALBUM_SUBSCRIPTION_STORE_ID_METHOD,
                ) ?: "getAlbumSubscriptionStoreId"
            },
            playbackStoreIdMethodName = {
                runtime.hookResolver.resolveClass(
                    AppleMusicHookPoint.LOCAL_MEDIA_PLAYER_CONTROLLER_STATE,
                ).target.runtimeMemberNameOrNull(
                    AppleMusicRuntimeMember.PLAYBACK_MEDIA_ITEM_PLAYBACK_STORE_ID_METHOD,
                ) ?: "getPlaybackStoreId"
            },
        )
        playbackMetadataCoordinator = ApplePlaybackMetadataCoordinator(
            hookResolver = runtime.hookResolver,
            catalogResolver = catalogLanguage.internalCatalogResolver,
            metadataStore = metadataOverrideStore,
            host = DefaultApplePlaybackMetadataCoordinatorHost(
                activePlayerFn = {
                    if (this::playbackHooks.isInitialized) playbackHooks.activePlayer() else null
                },
                configuredContentUiLanguageFn = {
                    if (AppleMusicOptimizationGate.isEnabled()) {
                        catalogLanguage.configuredContentUiLanguage()
                    } else {
                        AppleMusicPreferenceKeys.APPLE_MUSIC_CONTENT_UI_LANGUAGE_NONE
                    }
                },
                shouldOverrideAccountLanguageFn = { selection ->
                    AppleMusicOptimizationGate.isEnabled() &&
                        catalogLanguage.shouldOverrideAccountLanguage(selection)
                },
                shouldRestoreCjkOriginalMetadataFn = { metadata ->
                    AppleMusicOptimizationGate.isEnabled() &&
                        catalogLanguage.shouldRestoreCjkOriginalMetadata(metadata)
                },
                ensureContentItemMetadataHooksFn = { contentItemClass ->
                    if (AppleMusicOptimizationGate.isEnabled()) {
                        inAppMetadata().ensureContentItemMetadataHooks(contentItemClass)
                    }
                },
                setMetadataPlaybackMediaIdFn = { mediaId ->
                    inAppMetadata().setMetadataPlaybackMediaId(mediaId)
                },
                onCurrentPlaybackItemFn = { mediaId, playbackItem, queueId ->
                    if (
                        AppleMusicOptimizationGate.isEnabled() &&
                        this::missingLyricsHooks.isInitialized
                    ) {
                        missingLyricsHooks.onCurrentPlaybackItem(
                            contentSongId = mediaId,
                            item = playbackItem,
                            queueId = queueId,
                        )
                    }
                },
                onCurrentPlaybackTrackForArtworkFn = { mediaId, title, artist, playbackItem ->
                    animatedArtworkCoordinator.onPlaybackItemChanged(
                        songId = mediaId,
                        title = title,
                        artist = artist,
                        playbackItem = playbackItem,
                    )
                },
                effectiveMetadataAliasFn = { mediaId ->
                    if (AppleMusicOptimizationGate.isEnabled()) {
                        inAppMetadata().effectiveMetadataAlias(mediaId)
                    } else {
                        null
                    }
                },
                applyPlaybackMetadataOverrideFn = {
                    mediaId, alias, rememberLocalizedArtist, originalMetadata,
                    originalMetadataConfirmed,
                    ->
                    if (AppleMusicOptimizationGate.isEnabled()) {
                        inAppMetadata().applyPlaybackMetadataOverride(
                            mediaId = mediaId,
                            alias = alias,
                            rememberLocalizedArtist = rememberLocalizedArtist,
                            originalMetadata = originalMetadata,
                            originalMetadataConfirmed = originalMetadataConfirmed,
                        )
                    }
                },
                logMetadataIdentityFn = { event, details ->
                    inAppMetadata().logMetadataIdentity(
                        event = event,
                        details = details,
                    )
                },
                shouldShareOriginalSongLanguageFn = { localizedTitle, localizedArtist, alias ->
                    AppleMusicOptimizationGate.isEnabled() &&
                        inAppMetadata().shouldShareOriginalSongLanguage(
                            localizedTitle = localizedTitle,
                            localizedArtist = localizedArtist,
                            alias = alias,
                        )
                },
                rememberOriginalLanguageForArtistFn = { mediaId, language ->
                    if (AppleMusicOptimizationGate.isEnabled()) {
                        inAppMetadata().rememberOriginalLanguageForArtist(
                            mediaId,
                            language,
                        )
                    }
                },
                isRestoreOriginalMetadataEnabledFn = {
                    AppleMusicOptimizationGate.isEnabled() &&
                        catalogLanguage.isRestoreCjkOriginalMetadataEnabled()
                },
            ),
        )
        debugNetworkHooks = AppleDebugNetworkHooks(runtime)
        lyricsHooks = AppleLyricsSupplementHooks(
            runtime = runtime,
            preferences = { catalogLanguage.contentUiLanguagePrefs },
            playbackHooks = { playbackHooks },
            onlineSourceMenuHooks = { onlineSourceMenuHooks },
            lyricRequester = { lyricRequester },
            catalogResolver = {
                catalogLanguage.catalogResolverOrNull
            },
            applyConfiguredContentUiLanguageCallback = {
                catalogLanguage.applyConfiguredContentUiLanguage()
            },
            recordLyricsRequestSource = { requestId, source ->
                debugNetworkHooks.recordLyricsRequestSource(requestId, source)
            },
            currentPlaybackQueueMediaId =
                playbackMetadataCoordinator::currentPlaybackQueueMediaId,
            withPlaybackSongIdForVisibleLyrics =
                playbackMetadataCoordinator::withPlaybackSongIdForVisibleLyrics,
            registeredPlaybackItems = inAppMetadataRegistry::livePlaybackItems,
            registeredPlaybackItemId = inAppMetadataRegistry::playbackItemId,
            epoxyDataBindingFromHolderCallback = { holder ->
                inAppMetadata().dataBindingFromHolder(holder)
            },
            missingLyricsSupplement = { missingLyricsHooks },
        )
            missingLyricsHooks = AppleMissingLyricsHooks(
            runtime = runtime,
            preferences = { catalogLanguage.contentUiLanguagePrefs },
            currentPlaybackQueueMediaId =
                playbackMetadataCoordinator::currentPlaybackQueueMediaId,
            currentVisibleLyricsSongId = lyricsHooks::currentSongId,
            requestPresentationRefresh = { pointer, fragment, playbackItem ->
                val refreshStartedAtNanos = SystemClock.elapsedRealtimeNanos()
                val refreshSongId = lyricsHooks.currentSongId()
                lyricsHooks.requestMissingLyricsPresentationRefresh(
                    supplementPointer = pointer,
                    fragmentOverride = fragment,
                    currentPlaybackItem = playbackItem,
                )
                AppleSourceSwitchPerformanceDiagnostics.record(
                    songId = refreshSongId,
                    event = "presentation_refresh_dispatch",
                    durationNanos = SystemClock.elapsedRealtimeNanos() - refreshStartedAtNanos,
                    details = "pointer=${pointer != null},fragment=${fragment != null}," +
                        "playbackItem=${playbackItem != null}",
                )
            },
            requestBlankNativeLyricsPageRecovery = { fragment ->
                lyricsHooks.scheduleBlankNativeLyricsPageRecovery(fragment)
            },
            refreshVisibleSupplementTranslation = { update ->
                lyricsHooks.refreshVisibleMissingLyricsTranslation(update)
            },
            refreshNowPlaying = { mediaId ->
                val refreshStartedAtNanos = SystemClock.elapsedRealtimeNanos()
                AppleSourceSwitchPerformanceDiagnostics.stageForSong(
                    songId = mediaId,
                    stage = "refresh_now_playing_dispatch_started",
                    details = "thread=${Thread.currentThread().name}"
                )
                refreshMissingLyricsNowPlaying(
                    mediaId = mediaId,
                    refreshMetadataCallbacks = { id ->
                        AppleSourceSwitchPerformanceDiagnostics.stageForSong(
                            songId = id,
                            stage = "refresh_metadata_dispatch_started",
                            details = "thread=${Thread.currentThread().name}"
                        )
                        inAppMetadata().refreshMetadataCallbacks(id)
                        AppleSourceSwitchPerformanceDiagnostics.stageForSong(
                            songId = id,
                            stage = "refresh_metadata_dispatch_finished",
                            details = "thread=${Thread.currentThread().name}"
                        )
                    },
                    refreshPlaybackItemBindings = { id ->
                        AppleSourceSwitchPerformanceDiagnostics.stageForSong(
                            songId = id,
                            stage = "refresh_playback_binding_dispatch_started",
                            details = "thread=${Thread.currentThread().name}"
                        )
                        inAppMetadata().refreshPlaybackItemBindings(id)
                        AppleSourceSwitchPerformanceDiagnostics.stageForSong(
                            songId = id,
                            stage = "refresh_playback_binding_dispatch_finished",
                            details = "thread=${Thread.currentThread().name}"
                        )
                    },
                )
                AppleSourceSwitchPerformanceDiagnostics.stageForSong(
                    songId = mediaId,
                    stage = "refresh_now_playing_dispatch_finished",
                    details = "thread=${Thread.currentThread().name}"
                )
                AppleSourceSwitchPerformanceDiagnostics.record(
                    songId = mediaId,
                    event = "refresh_now_playing_dispatch_total",
                    durationNanos =
                        SystemClock.elapsedRealtimeNanos() - refreshStartedAtNanos,
                    details = "mediaId=${mediaId ?: "none"}",
                )
            },
        )
        onlineSourceMenuHooks = AppleOnlineSourceMenuHooks(
            runtime = runtime,
            nativeTranslationStore = lyricsHooks.nativeOnlineTranslationStore,
            currentSongId = {
                currentLyricsMenuSongId(
                    playbackSongId = playbackMetadataCoordinator.currentPlaybackQueueMediaId(),
                    visibleLyricsSongId = lyricsHooks.currentSongId(),
                )
            },
            visibleLyricsSongId = lyricsHooks::currentSongId,
            shouldHideMandarinPronunciation = lyricsHooks::shouldHideMandarinPronunciation,
            hasOnlineContentConsumption = lyricsHooks::hasCurrentOnlineContentConsumption,
            currentPresentedLyricsSource = lyricsHooks::currentPresentedLyricsSource,
            missingLyricsSourceInfo = { songId ->
                if (this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.sourceInfo(songId)
                } else {
                    null
                }
            },
            hasMissingLyricsSupplement = { songId ->
                this::missingLyricsHooks.isInitialized &&
                    missingLyricsHooks.hasSupplementContent(songId)
            },
            missingLyricsTranslationSource = { songId ->
                if (this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.translationSource(songId)
                } else {
                    null
                }
            },
            missingLyricsTranslationMatchPercentage = { songId, source ->
                if (this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.translationMatchPercentage(songId, source)
                } else {
                    null
                }
            },
            missingLyricsSourceContentState = { songId, source ->
                if (this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.sourceContentState(songId, source)
                } else {
                    null
                }
            },
            missingLyricsPronunciationMatchPercentage = { songId, source ->
                if (this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.pronunciationMatchPercentage(songId, source)
                } else {
                    null
                }
            },
            missingLyricsPronunciationSource = { songId ->
                if (this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.pronunciationSource(songId)
                } else {
                    null
                }
            },
            requestOnlineSource = { requestId, songId, contentType, source ->
                if (contentType == "lyrics" && this::missingLyricsHooks.isInitialized) {
                    missingLyricsHooks.lyricsSourceSelection.noteRequest(songId, source)
                }
                directPlayer?.requestOnlineLyricContentSource(
                    requestId = requestId,
                    songId = songId,
                    contentType = contentType,
                    source = source,
                ) == true
            },
            debugValue = lyricsHooks::debugAppleLyricsValue,
            configuredOrderedSources = {
                com.juren233.hyperlyricsenhanced.online.OnlineTranslationSourcePreferences
                    .orderedSources(catalogLanguage.contentUiLanguagePrefs)
                    .map { it.name }
            },
            alwaysShowSourceSwitch = lyricsHooks::isAlwaysShowSourceSwitchEnabled,
            hasNativeLyrics = { songId ->
                !songId.isNullOrBlank() &&
                    this::missingLyricsHooks.isInitialized &&
                    missingLyricsHooks.hasKnownNativeLyricsFor(songId)
            },
            availableLyricsSources = { songId ->
                if (this::missingLyricsHooks.isInitialized) {
                    val available = missingLyricsHooks.availableLyricsSources(songId)
                    if ("APPLE" in available) {
                        available
                    } else if (
                        catalogLanguage.contentUiLanguagePrefs?.getBoolean(
                            AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_FILL_MISSING_LYRICS,
                            AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_FILL_MISSING_LYRICS,
                        ) != true
                    ) {
                        available
                    } else {
                        (available +
                            com.juren233.hyperlyricsenhanced.online.OnlineTranslationSourcePreferences
                                .orderedSources(catalogLanguage.contentUiLanguagePrefs)
                                .map { it.name })
                            .distinct()
                    }
                } else {
                    emptyList()
                }
            },
        )
        playbackHooks = ApplePlaybackHooks(
            runtime = runtime,
            isAodLyricsEnabled = catalogLanguage::isAodLyricsEnabled,
            currentMetadataId = playbackMetadataCoordinator::currentMetadataId,
            currentLyricsSongId = lyricsHooks::currentSongId,
            queueItemMediaId = playbackMetadataCoordinator::queueItemMediaId,
            refreshCurrentQueueItem = playbackMetadataCoordinator::refreshCurrentQueueItem,
            isNetworkAutoSkipPreventionEnabled = {
                catalogLanguage.contentUiLanguagePrefs?.getBoolean(
                    AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_PREVENT_NETWORK_AUTO_SKIP,
                    AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_PREVENT_NETWORK_AUTO_SKIP,
                ) ?: AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_PREVENT_NETWORK_AUTO_SKIP
            },
            isVolumeBalanceEnabled = {
                catalogLanguage.contentUiLanguagePrefs?.getBoolean(
                    AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_VOLUME_BALANCE,
                    AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_VOLUME_BALANCE,
                ) ?: AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_VOLUME_BALANCE
            },
        )
        atmosphereVolumeDiagnostics = AppleAtmosVolumeDiagnostics(runtime)
        playbackMetadataHooks = ApplePlaybackMetadataHooks(
            runtime = runtime,
            playbackHooks = { playbackHooks },
            metadataCoordinator = playbackMetadataCoordinator,
        )
    }

    private fun observeNetworkAutoSkipPreference() {
        val prefs = catalogLanguage.contentUiLanguagePrefs ?: return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key == null ||
                key == AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_PREVENT_NETWORK_AUTO_SKIP
            ) {
                playbackHooks.onNetworkAutoSkipPreferenceChanged()
            }
        }
        networkAutoSkipPreferenceListener?.let { previous ->
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(previous) }
        }
        networkAutoSkipPreferenceListener = listener
        runCatching { prefs.registerOnSharedPreferenceChangeListener(listener) }
            .onFailure {
                ProviderLogger.error("Apple Music 弱网自动重试偏好监听注册失败", it)
            }
    }

    fun initializeProvider() {
        observeNetworkAutoSkipPreference()
        val directPlayer = AppleDirectPlayer(
            context = runtime.application,
            onOriginalMetadataRequested =
                playbackMetadataCoordinator::resolveOriginalMetadataOnDemand,
            onOnlineTranslationReceived = lyricsHooks::receiveNativeOnlineTranslation,
            onOnlineTranslationCleared = lyricsHooks::clearNativeOnlineTranslation,
            onMissingLyricsSupplementReceived = lyricsHooks::receiveMissingLyricsSupplement,
            onMissingLyricsSupplementCleared = missingLyricsHooks::clearSupplement,
            onOnlineTranslationSourceSwitchResult =
                { requestId, songId, contentType, requestedSource, actualSource, successful ->
                    var effectiveActualSource = actualSource
                    var effectiveSuccessful = successful
                    if (contentType == "lyrics") {
                        val appliedSource = missingLyricsHooks.onLyricsSourceSelectionChanged(
                            songId = songId,
                            source = actualSource,
                            successful = successful,
                        )
                        if (successful && appliedSource != null) {
                            effectiveActualSource = appliedSource
                            if (requestedSource != null && appliedSource != requestedSource) {
                                effectiveSuccessful = false
                            }
                        }
                    }
                    onlineSourceMenuHooks.receiveSourceSwitchResult(
                        requestId,
                        songId,
                        contentType,
                        requestedSource,
                        effectiveActualSource,
                        effectiveSuccessful,
                    )
                },
        ).also { it.start() }
        this.directPlayer = directPlayer
        val helper = runCatching {
            ProviderLogger.diagnostic("中央注册诊断: stage=provider_creating")
            LyriconFactory.createProvider(
                context = runtime.application,
                providerPackageName = Constants.PROVIDER_PACKAGE_NAME,
                playerPackageName = AppleMusicProviderOrchestrator.APPLE_MUSIC_PACKAGE,
                logo = ProviderLogo.fromBase64(Constants.ICON)
            ).also { provider ->
                val registered = runCatching { provider.register() }.getOrDefault(false)
                val service = runCatching { provider.service }.getOrNull()
                ProviderLogger.diagnostic(
                    "中央注册诊断: stage=register_returned, result=$registered, " +
                        "initialStatus=${runCatching { service?.connectionStatus }.getOrNull()}, " +
                        "serviceActive=${runCatching { service?.isActive }.getOrNull()}",
                )
                if (AppleProviderEnvironment.diagnosticsEnabled && service != null) {
                    runCatching {
                        service.addConnectionListener(object : ConnectionListener {
                            override fun onConnected(provider: LyriconProvider) {
                                ProviderLogger.diagnostic("中央注册诊断: stage=on_connected")
                            }

                            override fun onReconnected(provider: LyriconProvider) {
                                ProviderLogger.diagnostic("中央注册诊断: stage=on_reconnected")
                            }

                            override fun onDisconnected(provider: LyriconProvider) {
                                ProviderLogger.diagnostic(
                                    "中央注册诊断: stage=on_disconnected, " +
                                        "status=${runCatching { service.connectionStatus }.getOrNull()}",
                                )
                            }

                            override fun onConnectTimeout(provider: LyriconProvider) {
                                ProviderLogger.diagnostic("中央注册诊断: stage=on_connect_timeout")
                            }
                        })
                        ProviderLogger.diagnostic("中央注册诊断: stage=listener_installed")
                    }.onFailure {
                        ProviderLogger.debug(
                            "中央注册诊断: stage=listener_install_failed, error=${it.javaClass.name}",
                        )
                    }
                }
            }
        }.onFailure {
            ProviderLogger.error("Lyricon Central 提供器注册失败，使用内置直连", it)
        }.getOrNull()
        val activePlayer = helper?.player?.let { CompositeRemotePlayer(it, directPlayer) }
            ?: directPlayer
        lyricRequester = LyricRequester(runtime.hookResolver, runtime.application)
        PlaybackManager.init(
            remotePlayer = activePlayer,
            requester = lyricRequester,
            hookResolver = runtime.hookResolver,
            onMissingLyricsSupplementBuilt = lyricsHooks::receiveModuleMissingLyrics,
            hasKnownNativeLyrics = missingLyricsHooks::hasKnownNativeLyricsFor,
            isSupplementRevoked = missingLyricsHooks::isSupplementRevoked,
        )
        playbackHooks.attachRemotePlayer(activePlayer)
        playbackHooks.setDisplayTranslation(PreferencesMonitor.isTranslationSelected())
    }
}
