/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.annotation.SuppressLint
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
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
import android.view.ViewTreeObserver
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
import com.juren233.hyperlyricsenhanced.common.lyric.LyricMetadataKeys
import com.juren233.hyperlyricsenhanced.common.lyric.RomanizationPolicy
import com.juren233.hyperlyricsenhanced.lyric.model.Song as LocalSong
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderCall
import com.juren233.hle.providers.applemusic.xposed.util.extensions.ScreenStateMonitor
import com.juren233.hle.providers.applemusic.xposed.util.extensions.inflate
import com.juren233.hle.providers.applemusic.xposed.util.extensions.json
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleContentLocalizationHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleDebugNetworkHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.AppleFrameworkMetadataHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.ApplePlaybackHooks
import com.juren233.hle.providers.applemusic.xposed.hooks.FunctionalAppleMusicHookModule
import com.juren233.hle.providers.applemusic.xposed.lyrics.AppleOnlineSourceMenuHooks
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalReentryGuard
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalStack
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import io.github.proify.lyricon.lyric.model.Song as LyriconSong
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.ProviderConstants
import io.github.proify.lyricon.provider.ProviderLogo
import io.github.proify.lyricon.provider.RemotePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import android.content.SharedPreferences

/**
 * 无歌词补充：写入 ViewModel 结果并显式调用 I2 主结果入口。I2 会验证
 * SongInfo.adamId、安装歌词适配器，并通过 Apple 自身的 L2/N2/R2 链路收尾。
 */
internal fun AppleLyricsSupplementHooks.requestMissingLyricsPresentationRefresh(
    supplementPointer: Any? = null,
    fragmentOverride: Any? = null,
    currentPlaybackItem: Any? = null,
) {
    mainHandler.post {
        ProviderLogger.debug(
            "Apple Music 无歌词补充呈现刷新进入: method=" +
                "${appleLyricsResultPresentationMethod != null}, fragmentRef=" +
                "${presentationBinding.fragment() != null}, override=" +
                "${fragmentOverride != null}, supplement=${supplementPointer != null}, " +
                "currentPlaybackItem=${currentPlaybackItem != null}"
        )
        val method = appleLyricsResultPresentationMethod ?: return@post
        val fragment = fragmentOverride ?: presentationBinding.fragment() ?: return@post
        val pointer = supplementPointer
            ?: presentationBinding.pointer()
            ?: return@post
        if (supplementPointer != null) {
            if (!injectSupplementIntoViewModel(
                    fragment = fragment,
                    pointer = supplementPointer,
                    currentPlaybackItem = currentPlaybackItem,
                )
            ) {
                return@post
            }
        }
        val presentedSongId = runCatching {
            lyricsNativeCall(
                pointer,
                AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD,
            )
        }.getOrNull()?.let { this.nativeSongId(it) }
        if (presentedSongId != null) {
            scrollPresentationState.beginPresentation()
            ensureAppleLyricsScrollTracking(fragment, presentedSongId)
        }
        runCatching { method.invoke(fragment, pointer) }
            .onSuccess {
                if (supplementPointer != null && presentedSongId != null) {
                    // I2/结果呈现可能只更新 ViewModel，不经过原生歌词呈现 Hook。
                    // 仍走一次已有的完整 bind 清理路径，避免旧 holder 的翻译子行残留。
                    refreshAppleLyricsRecyclerView(
                        fragment = fragment,
                        expectedSongId = presentedSongId,
                        expectedRevision = null,
                    )
                }
                if (presentedSongId != null) {
                    // 排在完整 bind 请求之后重新登记恢复，确保最终位置校验发生在
                    // 新歌词 Adapter 的本轮布局，而不是旧 holder 尚未清理的中间态。
                    restoreAppleLyricsScrollSnapshot(fragment, presentedSongId)
                } else {
                    scrollPresentationState.finishPresentation()
                }
                ProviderLogger.debug("Apple Music 无歌词补充原生呈现已刷新")
            }
            .onFailure {
                scrollPresentationState.finishPresentation()
                ProviderLogger.error("Apple Music 无歌词补充原生呈现刷新失败", it)
            }
        ensureMissingLyricsTranslationButtonVisible(fragment)
        dismissAppleLyricsLoadingOverlay(fragment)
        mainHandler.postDelayed(
            { dismissAppleLyricsLoadingOverlay(fragment) },
            800L,
        )
        scheduleSupplementActiveLineUpdate()
    }
}

/**
 * 补充歌词已经通过结果 LiveData / I2 呈现后，Apple 仍可能因后续原生加载状态
 * 重新显示 `loading_progress` 遮罩。该遮罩覆盖在 RecyclerView 上方并拦截点击，
 * 对无歌词补充歌曲必须在每次呈现后强制隐藏。
 */
internal fun AppleLyricsSupplementHooks.dismissAppleLyricsLoadingOverlay(fragment: Any?) {
    fragment ?: return
    val root = runCatching {
        AppleReflection.call(
            fragment,
            lyricsUiMember(AppleMusicRuntimeMember.LYRICS_UI_ROOT_VIEW_GETTER),
        ) as? View
    }.getOrNull() ?: return
    val targetResourceName = lyricsUiMember(
        AppleMusicRuntimeMember.LYRICS_UI_LOADING_PROGRESS_RESOURCE_NAME
    )
    var hidden = 0
    fun hideLoadingView(view: View?, depth: Int) {
        if (view == null || depth > 4) return
        val entryName = runCatching {
            if (view.id == View.NO_ID) null else {
                view.resources.getResourceEntryName(view.id)
            }
        }.getOrNull()
        if (entryName == targetResourceName) {
            if (view.visibility != View.GONE) {
                view.visibility = View.GONE
                view.isClickable = false
                hidden += 1
            }
            // Apple 可能在任意后续回调里把遮罩重新置为 VISIBLE。把抑制动作
            // 绑定到该 View 自己的 layout 变化上，不再依赖固定延迟窗口。
            if (viewTracking.markLoadingViewSuppressedIfNew(view)) {
                view.addOnLayoutChangeListener(
                    object : View.OnLayoutChangeListener {
                        override fun onLayoutChange(
                            changedView: View,
                            left: Int,
                            top: Int,
                            right: Int,
                            bottom: Int,
                            oldLeft: Int,
                            oldTop: Int,
                            oldRight: Int,
                            oldBottom: Int,
                        ) {
                            val currentSong = currentAppleLyricsSongId ?: currentPlaybackQueueMediaId()
                            val hasSupplement = currentSong != null && missingLyricsSupplement().hasSupplementContent(currentSong)
                            if (hasSupplement && changedView.visibility != View.GONE) {
                                changedView.visibility = View.GONE
                                changedView.isClickable = false
                                ProviderLogger.debug(
                                    "Apple Music 无歌词补充加载遮罩再次显示并被抑制: " +
                                        "id=$targetResourceName"
                                )
                            }
                        }
                    }
                )
            }
        }
        (view as? ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) {
                hideLoadingView(group.getChildAt(index), depth + 1)
            }
        }
    }
    hideLoadingView(root, 0)
    if (hidden > 0) {
        ProviderLogger.debug(
            "Apple Music 无歌词补充加载遮罩已隐藏: id=$targetResourceName, count=$hidden"
        )
    }
}

/** translations_button 是否必须保持可见：补充歌词页，或开启了「始终显示切换源按钮」。 */
internal fun AppleLyricsSupplementHooks.shouldKeepTranslationButtonVisible(songId: String?): Boolean =
    isAlwaysShowSourceSwitchEnabled() || missingLyricsSupplement().hasSupplementContent(songId)

/**
 * 无歌词补充歌曲的播放页必须始终保留 translations_button，否则用户无法进入
 * 来源菜单选择歌词来源。Apple 会在翻译尚未回传时把该按钮置 GONE，这里在补充页
 * 呈现成功后强制恢复 VISIBLE，并持续监听布局变化。
 * 开启「始终显示切换源按钮」后，对所有歌曲同样处理。
 */
internal fun AppleLyricsSupplementHooks.ensureMissingLyricsTranslationButtonVisible(fragment: Any?) {
    fragment ?: return
    val songId = currentAppleLyricsSongId
        ?: currentPlaybackQueueMediaId()
        ?: return
    if (!shouldKeepTranslationButtonVisible(songId)) return
    val root = runCatching {
        AppleReflection.call(
            fragment,
            lyricsUiMember(AppleMusicRuntimeMember.LYRICS_UI_ROOT_VIEW_GETTER),
        ) as? View
    }.getOrNull() ?: return
    var forced = 0
    fun forceButton(view: View?, depth: Int) {
        if (view == null || depth > 6) return
        val entryName = runCatching {
            if (view.id == View.NO_ID) null else {
                view.resources.getResourceEntryName(view.id)
            }
        }.getOrNull()
        if (entryName == "translations_button") {
            if (view.visibility != View.VISIBLE || !view.isEnabled) {
                view.visibility = View.VISIBLE
                view.isEnabled = true
                view.isClickable = true
                forced += 1
            }
            if (viewTracking.markTranslationButtonForcedIfNew(view)) {
                view.addOnLayoutChangeListener { changedView, _, _, _, _, _, _, _, _ ->
                    if (
                        shouldKeepTranslationButtonVisible(songId) &&
                        changedView.visibility != View.VISIBLE
                    ) {
                        changedView.visibility = View.VISIBLE
                        changedView.isEnabled = true
                        changedView.isClickable = true
                    }
                }
                // 按钮被置 GONE 后自身不再参与布局，上面的监听收不到；父布局此时仍会重新布局。
                // 回调处于布局过程中，恢复可见会再次请求布局，所以排到本轮布局之后。
                (view.parent as? View)?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (
                        view.visibility != View.VISIBLE &&
                        shouldKeepTranslationButtonVisible(songId)
                    ) {
                        view.post {
                            if (
                                view.visibility != View.VISIBLE &&
                                shouldKeepTranslationButtonVisible(songId)
                            ) {
                                view.visibility = View.VISIBLE
                                view.isEnabled = true
                                view.isClickable = true
                            }
                        }
                    }
                }
            }
        }
        (view as? ViewGroup)?.let { group ->
            for (index in 0 until group.childCount) {
                forceButton(group.getChildAt(index), depth + 1)
            }
        }
    }
    forceButton(root, 0)
    if (forced > 0) {
        ProviderLogger.debug(
            "Apple Music 补充歌词翻译按钮已强制可见: id=$songId, count=$forced"
        )
    }
}

/** 与 Apple 自身链路一致：时间轴地图 + 结果 LiveData，让原生观察者接管显示。 */
internal fun AppleLyricsSupplementHooks.injectSupplementIntoViewModel(
    fragment: Any,
    pointer: Any,
    currentPlaybackItem: Any?,
): Boolean {
    val viewModel = runCatching {
        AppleReflection.field(
            fragment,
            lyricsUiMember(AppleMusicRuntimeMember.LYRICS_UI_VIEW_MODEL_FIELD),
        )
    }.getOrNull() ?: run {
        ProviderLogger.debug(
            "Apple Music 无歌词补充注入跳过: reason=view_model_missing, " +
            "fragment=${fragment.javaClass.name}"
        )
        return false
    }
    if (!synchronizeSupplementPlaybackItem(viewModel, pointer, currentPlaybackItem)) {
        // 冷启动时兼容的 PlaybackItem 可能晚于补充模型就绪；此时仍先构建时间轴
        // 并写入结果 LiveData，让歌词页立即显示当前补充指针。待 onCurrentPlaybackItem
        // 捕获到真实条目后，现有刷新链会再次同步并覆盖。
        ProviderLogger.debug(
            "Apple Music 无歌词补充注入降级: reason=playback_item_sync_deferred, " +
                "pointerSongId=${nativeSongId(lyricsNativeCall(
                    pointer,
                    AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD,
                ))}"
        )
    }
    runCatching {
        hookResolver.resolveMethod(AppleMusicHookPoint.LYRICS_VIEW_MODEL_BUILD).method
    }.getOrNull()?.let { buildMethod ->
        runCatching { buildMethod.invoke(viewModel, pointer) }
            .onSuccess {
                ProviderLogger.debug("Apple Music 无歌词补充时间轴地图已构建")
            }
            .onFailure {
                ProviderLogger.error("Apple Music 无歌词补充时间轴地图构建失败", it)
            }
    }
    val resultLiveData = runCatching {
        AppleReflection.call(
            viewModel,
            lyricsRuntimeMember(
                AppleMusicRuntimeMember.LYRICS_VIEW_MODEL_RESULT_GETTER
            ),
        )
    }.getOrNull() ?: return false
    // 结果 LiveData 的值类型为 kotlin.Pair<SongInfoPtr, Exception>（6.5.1 DEX：
    // PlayerLyricsViewFragment$14.onChanged 先取 first 再取 second）。
    val resultValue = runCatching {
        val pairClass = classLoader.loadClass("kotlin.Pair")
        pairClass
            .getConstructor(Any::class.java, Any::class.java)
            .newInstance(pointer, null)
    }.getOrNull() ?: return false
    runCatching {
        AppleReflection.call(resultLiveData, "setValue", resultValue)
    }.recoverCatching {
        AppleReflection.call(resultLiveData, "postValue", resultValue)
    }.onSuccess {
        ProviderLogger.debug("Apple Music 无歌词补充结果 LiveData 已写入")
    }.onFailure {
        ProviderLogger.error("Apple Music 无歌词补充结果 LiveData 写入失败", it)
    }
    return true
}

/**
 * 冷启动时歌词 Fragment 可能先绑定恢复队列中的上一首歌。补充指针注入前必须
 * 先让同一个 ViewModel 消费当前 PlaybackItem，否则适配器内容与页面标题会属于
 * 不同歌曲。
 */
internal fun AppleLyricsSupplementHooks.synchronizeSupplementPlaybackItem(
    viewModel: Any,
    pointer: Any,
    currentPlaybackItem: Any?,
): Boolean {
    val expectedSongId = runCatching {
        lyricsNativeCall(
            pointer,
            AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD,
        )
    }.getOrNull()?.let { this.nativeSongId(it) }
    if (expectedSongId.isNullOrBlank()) {
        ProviderLogger.debug(
            "Apple Music 无歌词补充注入跳过: reason=supplement_song_id_missing"
        )
        return false
    }
    val loadMethod = appleLyricsLoadMethod ?: runCatching {
        hookResolver.resolveMethod(AppleMusicHookPoint.LYRICS_VIEW_MODEL_LOAD).method
    }.getOrNull() ?: return false
    val expectedType = loadMethod.parameterTypes.singleOrNull() ?: run {
        ProviderLogger.debug(
            "Apple Music 无歌词补充注入跳过: reason=load_signature_mismatch, " +
                "parameterCount=${loadMethod.parameterTypes.size}"
        )
        return false
    }
    val candidates = buildList<Any?> {
        add(currentPlaybackItem)
        addAll(registeredPlaybackItems(expectedSongId))
    }
    val playbackItem = selectLyricsViewModelPlaybackItem(
        expectedSongId = expectedSongId,
        expectedType = expectedType,
        candidates = candidates,
        registeredSongId = registeredPlaybackItemId,
        runtimeSongId = ::playbackItemSongId,
    ) ?: run {
        if (AppleProviderEnvironment.diagnosticsEnabled) {
            val candidateSummary = candidates.filterNotNull().joinToString(limit = 16) { item ->
                val itemId = registeredPlaybackItemId(item) ?: playbackItemSongId(item)
                "${item.javaClass.name}:$itemId"
            }
            ProviderLogger.diagnostic(
                "Apple Music 无歌词补充注入跳过: " +
                    "reason=compatible_playback_item_missing, expectedId=$expectedSongId, " +
                    "expectedType=${expectedType.name}, candidates=[$candidateSummary]"
            )
        }
        return false
    }
    val itemSongId = registeredPlaybackItemId(playbackItem)
        ?: playbackItemSongId(playbackItem)
    val binding = playbackBinding.snapshot()
    val boundItemId = binding.item?.let { item ->
        registeredPlaybackItemId(item) ?: playbackItemSongId(item)
    }
    if (binding.viewModel === viewModel && boundItemId == expectedSongId) {
        return true
    }
    return runCatching {
        loadMethod.invoke(viewModel, playbackItem)
    }.onSuccess {
        playbackBinding.rememberLoad(viewModel, playbackItem)
        ProviderLogger.debug(
            "Apple Music 无歌词补充已同步当前 PlaybackItem: " +
                "previousId=$boundItemId, currentId=$itemSongId"
        )
    }.onFailure {
        ProviderLogger.error("Apple Music 无歌词补充同步当前 PlaybackItem 失败", it)
    }.isSuccess
}

internal fun AppleLyricsSupplementHooks.playbackItemSongId(item: Any): String? = runCatching {
    AppleReflection.call(
        item,
        lyricsSongMember(AppleMusicRuntimeMember.LYRICS_SONG_ID_METHOD),
    )?.toString()
}.getOrNull()?.takeIf(String::isNotBlank)

internal fun AppleLyricsSupplementHooks.refreshAppleLyricsSupplementPresentation(
    expectedSongId: String? = null,
    expectedRevision: Long? = null,
    deferWhileSourceMenuShowing: Boolean = true,
    syncDisplayFlags: Boolean = false,
) {
    if (AppleProviderEnvironment.diagnosticsEnabled) {
        ProviderLogger.debug(
            "[LyricsScrollDiag] refreshAppleLyricsSupplementPresentation: expectedSongId=$expectedSongId, revision=$expectedRevision"
        )
    }
    mainHandler.post {
        val activeMenuSongId = onlineSourceMenuHooks().activeMenuSongId()
        val activeMenuShowing = onlineSourceMenuHooks().isActiveMenuShowing()
        if (
            deferWhileSourceMenuShowing &&
            shouldDeferNativeTranslationPresentationRefresh(
                activeMenuSongId = activeMenuSongId,
                popupShowing = activeMenuShowing,
                expectedSongId = expectedSongId,
            )
        ) {
            deferNativeTranslationPresentationRefresh(
                expectedSongId = expectedSongId ?: requireNotNull(activeMenuSongId),
                expectedRevision = expectedRevision,
                syncDisplayFlags = syncDisplayFlags,
            )
            return@post
        }
        onlineSourceMenuHooks().clearInactiveMenu()
        val method = appleLyricsPresentationMethod ?: return@post
        val binding = presentationBinding.snapshot()
        val fragment = binding.fragment ?: return@post
        val pointer = binding.pointer ?: return@post
        val songNative = runCatching {
            lyricsNativeCall(pointer, AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
        }.getOrNull() ?: return@post
        val currentSongId = nativeSongId(songNative)
        if (!expectedSongId.isNullOrBlank() && expectedSongId != currentSongId) {
            ProviderLogger.debug(
                "跳过非当前 Apple Music 在线翻译页面刷新: " +
                    "expected=$expectedSongId, current=$currentSongId"
            )
            return@post
        }
        if (
            expectedRevision != null &&
            !nativeOnlineTranslationStore.isCurrentRevision(
                songId = currentSongId,
                revision = expectedRevision,
            )
        ) {
            ProviderLogger.debug(
                "跳过过期 Apple Music 在线翻译页面刷新: " +
                    "id=$currentSongId, revision=$expectedRevision"
            )
            return@post
        }
        onAppleLyricsDisplayTrackChanged(currentSongId)
        currentSongId?.let { ensureAppleLyricsScrollTracking(fragment, it) }
        ensureAppleLyricTextHooks(songNative)
        applyAppleNativeSupplementSelection(songNative)
        runCatching {
            method.invoke(fragment, pointer)
        }.onSuccess {
            refreshAppleLyricsRecyclerView(
                fragment = fragment,
                expectedSongId = currentSongId,
                expectedRevision = expectedRevision,
                syncDisplayFlags = syncDisplayFlags,
            )
            ProviderLogger.debug(
                "Apple Music 在线翻译页面已轻量刷新: " +
                    "id=$currentSongId, revision=${expectedRevision ?: "none"}"
            )
        }.onFailure {
            ProviderLogger.error("Apple Music 在线翻译页面轻量刷新失败", it)
        }
    }
}

/**
 * 翻译覆盖层变化时保留现有 SongInfo 指针，只重绑歌词列表当前可见的行。
 * Apple 的文本 getter 会从 Store 动态读取翻译；这里不再重新调用完整呈现方法，
 * 也不发送带 payload 的 notify（Apple karaoke holder 会把翻译子行重复追加）。
 */
internal fun AppleLyricsSupplementHooks.refreshVisibleMissingLyricsTranslation(update: AppleMissingLyricsPresentationUpdate) {
    val expectedSongId = update.songId?.takeIf(String::isNotBlank) ?: return
    mainHandler.post {
        if (!missingLyricsSupplement().store.isCurrentPresentation(update)) return@post
        val binding = presentationBinding.snapshot()
        if (binding.songId != expectedSongId) return@post
        val fragment = binding.fragment ?: return@post
        val pointer = binding.pointer ?: return@post
        if (!missingLyricsSupplement().isSupplementPointer(pointer)) return@post
        val songNative = runCatching {
            lyricsNativeCall(pointer, AppleMusicRuntimeMember.LYRICS_NATIVE_POINTER_GET_METHOD)
        }.getOrNull() ?: return@post
        if (nativeSongId(songNative) != expectedSongId) return@post

        ensureAppleLyricTextHooks(songNative)
        applyAppleNativeSupplementSelection(songNative)
        ensureMissingLyricsTranslationButtonVisible(fragment)
        val recyclerView = resolveAppleLyricsRecyclerView(fragment) ?: return@post
        val ticket = presentationBinding.ticket()
        refreshVisibleAppleLyricsRows(recyclerView, expectedSongId, isCurrent = {
            presentationBinding.isCurrent(ticket) &&
                missingLyricsSupplement().store.isCurrentPresentation(update)
        })
    }
}

internal fun AppleLyricsSupplementHooks.deferNativeTranslationPresentationRefresh(
    expectedSongId: String,
    expectedRevision: Long?,
    syncDisplayFlags: Boolean = false,
) {
    val update = AppleLyricsPresentationUpdate(expectedSongId, expectedRevision, syncDisplayFlags)
    if (!deferredTranslationPresentation.offer(update)) return
    mainHandler.postDelayed(
        {
            val deferred = deferredTranslationPresentation.take() ?: return@postDelayed
            val deferredSongId = deferred.songId ?: return@postDelayed
            val popupStillShowing =
                onlineSourceMenuHooks().isMenuShowingForSong(deferredSongId)
            if (popupStillShowing) {
                deferNativeTranslationPresentationRefresh(
                    expectedSongId = deferredSongId,
                    expectedRevision = deferred.revision,
                    syncDisplayFlags = deferred.syncDisplayFlags,
                )
                return@postDelayed
            }
            refreshAppleLyricsSupplementPresentation(
                expectedSongId = deferredSongId,
                expectedRevision = deferred.revision,
                deferWhileSourceMenuShowing = false,
                syncDisplayFlags = deferred.syncDisplayFlags,
            )
        },
        100L,
    )
}

internal fun AppleLyricsSupplementHooks.shouldDeferNativeTranslationPresentationRefresh(
    activeMenuSongId: String?,
    popupShowing: Boolean,
    expectedSongId: String?,
): Boolean =
    popupShowing &&
        !activeMenuSongId.isNullOrBlank() &&
        (expectedSongId.isNullOrBlank() || activeMenuSongId == expectedSongId)

internal fun AppleLyricsSupplementHooks.isNativeOnlineTranslationEnabled(): Boolean {
    val prefs = contentUiLanguagePrefs ?: return false
    return prefs.getBoolean(
        AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_MATCH_ONLINE_TRANSLATION,
        AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_MATCH_ONLINE_TRANSLATION,
    ) && prefs.getBoolean(
        AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_NATIVE_ONLINE_TRANSLATION,
        AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_NATIVE_ONLINE_TRANSLATION,
    )
}

/** 「始终显示切换源按钮」：歌词页的翻译按钮与三个来源切换项对所有歌曲常驻。 */
internal fun AppleLyricsSupplementHooks.isAlwaysShowSourceSwitchEnabled(): Boolean {
    val prefs = contentUiLanguagePrefs ?: return false
    return prefs.getBoolean(
        AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_ALWAYS_SHOW_SOURCE_SWITCH,
        AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_ALWAYS_SHOW_SOURCE_SWITCH,
    )
}

/** 核心回传的在线内容是否要接收：自动补全开着，或来源弹窗需要它的来源状态与手动选择结果。 */
internal fun AppleLyricsSupplementHooks.acceptsOnlineContent(): Boolean =
    isNativeOnlineTranslationEnabled() || isAlwaysShowSourceSwitchEnabled()

/**
 * 已接收的在线翻译能否呈现到歌词页。自动补全关闭时，只有用户在来源弹窗里手动选的来源
 * （核心以覆盖标记回传）才呈现；自动补全的内容不会因为开了来源弹窗而出现在歌词页。
 */
internal fun AppleLyricsSupplementHooks.presentsOnlineTranslation(songId: String?): Boolean =
    isNativeOnlineTranslationEnabled() || overridesNativeTranslation(songId)

internal fun AppleLyricsSupplementHooks.presentsOnlinePronunciation(songId: String?): Boolean =
    isNativeOnlineTranslationEnabled() || overridesNativePronunciation(songId)

/** 用户手动选的翻译来源正在替换 Apple 自带翻译：该来源有内容的行优先于官方文本。 */
internal fun AppleLyricsSupplementHooks.overridesNativeTranslation(songId: String?): Boolean =
    isAlwaysShowSourceSwitchEnabled() &&
        nativeOnlineTranslationStore.translationOverridesNative(songId)

internal fun AppleLyricsSupplementHooks.overridesNativePronunciation(songId: String?): Boolean =
    isAlwaysShowSourceSwitchEnabled() &&
        nativeOnlineTranslationStore.pronunciationOverridesNative(songId)

internal object AppleHideMandarinPronunciationCache {
    private const val PREF_TTL_MS = 500L
    private const val DECISION_TTL_MS = 500L

    @Volatile
    private var lastPrefReadUptimeMs: Long = 0L

    @Volatile
    private var cachedPrefEnabled: Boolean = false

    @Volatile
    private var lastDecisionUptimeMs: Long = 0L

    @Volatile
    private var lastDecisionSongId: String? = null

    @Volatile
    private var lastDecisionResult: Boolean = false

    fun invalidate() {
        lastPrefReadUptimeMs = 0L
        lastDecisionUptimeMs = 0L
        lastDecisionSongId = null
    }

    fun readPrefCached(readNow: () -> Boolean): Boolean {
        val now = runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)
        if (now > 0L && lastPrefReadUptimeMs > 0L && now - lastPrefReadUptimeMs < PREF_TTL_MS) {
            return cachedPrefEnabled
        }
        return readNow().also { value ->
            cachedPrefEnabled = value
            if (now > 0L) lastPrefReadUptimeMs = now
        }
    }

    fun getDecisionIfFresh(songId: String?): Boolean? {
        if (songId == null) return null
        val now = runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)
        if (now > 0L &&
            lastDecisionUptimeMs > 0L &&
            now - lastDecisionUptimeMs < DECISION_TTL_MS &&
            lastDecisionSongId == songId
        ) {
            return lastDecisionResult
        }
        return null
    }

    fun putDecision(songId: String?, result: Boolean) {
        if (songId == null) return
        val now = runCatching { SystemClock.uptimeMillis() }.getOrDefault(0L)
        if (now <= 0L) return
        lastDecisionSongId = songId
        lastDecisionResult = result
        lastDecisionUptimeMs = now
    }
}

internal fun AppleLyricsSupplementHooks.isHideMandarinPinyinEnabled(): Boolean {
    val prefs = contentUiLanguagePrefs ?: return false
    return AppleHideMandarinPronunciationCache.readPrefCached {
        prefs.getBoolean(
            AppleMusicPreferenceKeys.KEY_HOOK_APPLE_MUSIC_HIDE_MANDARIN_PINYIN,
            AppleMusicPreferenceKeys.DEFAULT_HOOK_APPLE_MUSIC_HIDE_MANDARIN_PINYIN,
        )
    }
}


internal fun AppleLyricsSupplementHooks.shouldHideMandarinPronunciation(
    songId: String? = null,
    pronunciationLanguages: Collection<String> = emptyList(),
    lyricObject: Any? = null,
): Boolean {
    // 策略在开关关闭时恒为 false；先判断开关，免去每次读取注音都拼流派与语言列表。
    if (!isHideMandarinPinyinEnabled()) return false
    val lyricContext = lyricObject?.let(pronunciationState::contextFor)
    val resolvedSongId = songId ?: lyricContext?.songId ?: currentAppleLyricsSongId
    if (pronunciationLanguages.isEmpty() && lyricContext == null) {
        AppleHideMandarinPronunciationCache.getDecisionIfFresh(resolvedSongId)?.let { return it }
    }
    val genre = resolvedSongId?.let { id ->
        sequenceOf(MediaMetadataCache.getMetadataById(id)?.genre)
            .plus(
                catalogResolver()?.cachedCatalogGenres(id)?.asSequence()
                    ?: emptySequence()
            )
            .filterNotNull()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .joinToString(", ")
            .takeIf(String::isNotEmpty)
    }
    val resolvedPronunciationLanguages = buildList {
        addAll(pronunciationLanguages)
        addAll(lyricContext?.pronunciationLanguages.orEmpty())
        resolvedSongId?.let { id ->
            addAll(pronunciationState.languages(id).orEmpty())
        }
    }.map(String::trim).filter(String::isNotEmpty).distinct()
    val result = ApplePronunciationVisibilityPolicy.shouldHide(
        genre = genre,
        pronunciationLanguages = resolvedPronunciationLanguages,
        hideMandarinPinyin = true,
    )
    if (pronunciationLanguages.isEmpty() && lyricContext == null) {
        AppleHideMandarinPronunciationCache.putDecision(resolvedSongId, result)
    }
    return result
}
