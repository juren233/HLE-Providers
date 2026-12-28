/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.juren233.hle.providers.applemusic.xposed.internal.ThreadLocalStack
import com.juren233.hle.providers.applemusic.xposed.internal.WeakIdentityMap
import com.juren233.hle.providers.applemusic.xposed.internal.WeakReferenceBuckets
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.LinkedHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

internal class AppleDataBindingMetadataHooks(
    private val runtime: AppleMusicProviderRuntime,
    internal val host: AppleDataBindingMetadataHost,
) {
    private companion object {
        const val MAX_GENERIC_RECYCLER_MEDIA_IDS = 512
        /** 同一 `(binding, mediaId, bindGeneration)` 在稳态播放进度条频繁触发 `executePendingBindings` 时的最小复检间隔。 */
        const val STEADY_EXECUTE_RECHECK_INTERVAL_MS = 1_000L

        /** 歌词逐字内部词级布局根视图 ID 名；这些轻量绑定永不承载曲目/专辑元数据，跳过 capture 以消除切句绑行开销。 */
        val LYRICS_WORD_BINDING_ROOT_ID_NAMES = arrayOf(
            "song_lyrics_word",
            "song_lyrics_bg_word",
            "song_lyrics_word_pronunciation",
            "song_lyrics_word_pronunciation_bg",
            "lyrics_pronunciation_vertical_group",
            "lyrics_karaoke_non_breaking_span",
        )
    }

    @Volatile
    private var cachedLyricsWordBindingRootIds: IntArray? = null

    private fun isLyricsWordBindingRoot(root: View): Boolean {
        val id = root.id
        if (id == View.NO_ID || id == 0) return false
        val ids = cachedLyricsWordBindingRootIds ?: resolveLyricsWordBindingRootIds(root).also {
            cachedLyricsWordBindingRootIds = it
        }
        for (i in ids.indices) {
            if (ids[i] == id) return true
        }
        return false
    }

    private fun resolveLyricsWordBindingRootIds(root: View): IntArray {
        val res = root.resources ?: return IntArray(0)
        val out = IntArray(LYRICS_WORD_BINDING_ROOT_ID_NAMES.size)
        var count = 0
        for (name in LYRICS_WORD_BINDING_ROOT_ID_NAMES) {
            val resolved = runCatching {
                res.getIdentifier(name, "id", AppleLyricsBlurHooks.APPLE_MUSIC_PACKAGE)
            }.getOrDefault(0)
            if (resolved != 0) {
                out[count++] = resolved
            }
        }
        return if (count == out.size) out else out.copyOf(count)
    }

    internal data class SteadyExecuteCheck(
        val mediaId: String,
        val bindGeneration: Long,
        val checkedAtElapsedMs: Long,
    )
    private val profiledNotifyItemChanged by lazy { runtime.profiledRecyclerNotifyItemChanged() }

    private val bindingRefs = WeakReferenceBuckets<String, Any>()
    /** 模型对象（ContentItem/MediaEntity/Attributes）到引用它的 DataBinding 的 O(1) 反向索引。 */
    internal val modelBindings = WeakIdentityMap<Any, ConcurrentLinkedQueue<WeakReference<Any>>>()
    /** 尚待在首次 executePendingBindings 或解析时建索引的候选 DataBinding（仅限含非 UI 字段的绑定类）。 */
    internal val unindexedCandidateBindings = WeakIdentityMap<Any, Long>()
    internal val bindingMediaIds =
        Collections.synchronizedMap(WeakHashMap<Any, String>())
    internal val bindingRootViews =
        Collections.synchronizedMap(WeakHashMap<Any, WeakReference<View>>())
    internal val bindingsByRoot = WeakIdentityMap<View, WeakReference<Any>>()
    private val activeRecyclerBindCaptures = ThreadLocalStack<RecyclerBindCapture>()
    internal val recyclerRootMediaIds = WeakIdentityMap<View, Set<String>>()
    private val recyclerRootVisibleResolutionIds = WeakIdentityMap<View, Set<String>>()
    internal val genericRecyclerItemRefs =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, ConcurrentLinkedQueue<InAppRecyclerItemRef>>(
                MAX_GENERIC_RECYCLER_MEDIA_IDS,
                0.75f,
                true,
            ) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<
                        String,
                        ConcurrentLinkedQueue<InAppRecyclerItemRef>,
                        >?,
                ): Boolean = size > MAX_GENERIC_RECYCLER_MEDIA_IDS
            }
        )
    internal val appliedAliases =
        Collections.synchronizedMap(WeakHashMap<Any, AppliedMetadataAlias>())
    internal val pendingRefreshes =
        Collections.synchronizedMap(WeakHashMap<Any, PendingDataBindingRefresh>())
    private val bindGenerations = Collections.synchronizedMap(WeakHashMap<Any, Long>())
    internal val resolveMissGenerations = Collections.synchronizedMap(WeakHashMap<Any, Long>())
    internal val steadyExecuteChecks =
        Collections.synchronizedMap(WeakHashMap<Any, SteadyExecuteCheck>())
    internal val visibleResolutionPosts =
        Collections.synchronizedMap(
            WeakHashMap<Any, PendingVisibleDataBindingResolution>()
        )
    internal val bindingContentFields = ConcurrentHashMap<Class<*>, List<Field>>()
    private val bindingFieldsByHolderClass = ConcurrentHashMap<Class<*>, List<Field>>()
    internal val holderItemViewFieldsByClass = ConcurrentHashMap<Class<*>, List<Field>>()
    internal val recyclerFieldByRecyclerClass = ConcurrentHashMap<Class<*>, List<Field>>()

    @Volatile
    internal var bindingBaseClass: Class<*>? = null
    @Volatile
    internal var recyclerViewClass: Class<*>? = null
    @Volatile
    private var invalidateAllMethod: Method? = null
    @Volatile
    private var executePendingBindingsMethod: Method? = null
    @Volatile
    private var setVariableMethod: Method? = null
    @Volatile
    private var brClass: Class<*>? = null
    @Volatile
    private var titleVariableId: Int? = null
    @Volatile
    private var subtitleVariableId: Int? = null
    private val resolvedVariableIds = ConcurrentHashMap<String, Int>()
    private val visibleRectScratch = ThreadLocal.withInitial { Rect() }

    fun installDataBindingHooks() {
        runCatching {
            val resolvedClasses = runtime.hookResolver.resolveClasses(
                AppleMusicHookPoint.DATA_BINDING_RUNTIME_CLASSES
            )
            val classesByRole = resolvedClasses.associateBy { resolved ->
                resolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_RUNTIME_ROLE
                )
            }
            val bindingResolved = checkNotNull(classesByRole["binding"])
            val bindingClass = bindingResolved.clazz
            val observableClass = checkNotNull(classesByRole["observable"]?.clazz)
            val brResolved = checkNotNull(classesByRole["br"])
            bindingBaseClass = bindingClass
            bindingFieldsByHolderClass.clear()
            recyclerViewClass = classesByRole["recycler"]?.clazz
            recyclerFieldByRecyclerClass.clear()
            brClass = brResolved.clazz
            resolvedVariableIds.clear()
            val registrationMethod = AppleReflection.findMethod(
                bindingClass,
                bindingResolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_REGISTRATION_METHOD
                ),
                parameterTypes = listOf(Int::class.javaPrimitiveType!!, observableClass),
            )
            invalidateAllMethod = AppleReflection.findMethod(
                bindingClass,
                bindingResolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_INVALIDATE_METHOD
                ),
                parameterCount = 0,
            )
            executePendingBindingsMethod = AppleReflection.findMethod(
                bindingClass,
                bindingResolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_EXECUTE_METHOD
                ),
                parameterCount = 0,
            )
            setVariableMethod = AppleReflection.findMethod(
                bindingClass,
                bindingResolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_SET_VARIABLE_METHOD
                ),
                parameterTypes = listOf(
                    Int::class.javaPrimitiveType!!,
                    Any::class.java,
                ),
            )
            titleVariableId = brResolved.clazz.getDeclaredField(
                brResolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_TITLE_VARIABLE_FIELD
                )
            ).apply { isAccessible = true }.getInt(null)
            subtitleVariableId = brResolved.clazz.getDeclaredField(
                brResolved.target.runtimeMemberName(
                    AppleMusicRuntimeMember.DATA_BINDING_SUBTITLE_VARIABLE_FIELD
                )
            ).apply { isAccessible = true }.getInt(null)
            val executeMethod = requireNotNull(executePendingBindingsMethod)
            val bindingConstructor = bindingClass.getDeclaredConstructor(
                Any::class.java,
                View::class.java,
                Int::class.javaPrimitiveType!!,
            ).apply { isAccessible = true }
            runtime.hookRegistrar.installHook(bindingConstructor, after = { chain, _ ->
                val binding = chain.thisObject ?: return@installHook
                val root = chain.args.getOrNull(1) as? View
                if (root != null && isLyricsWordBindingRoot(root)) return@installHook
                capture(binding, root)
            })
            runtime.hookRegistrar.installHook(registrationMethod, after = { chain, _ ->
                val binding = chain.thisObject ?: return@installHook
                capture(binding)
                val contentItem = chain.args.getOrNull(1) ?: return@installHook
                val contentItemClass = classesByRole["content_item"]?.clazz
                    ?: return@installHook
                if (!contentItemClass.isInstance(contentItem)) return@installHook
                val mediaId = host.contentItemMediaId(contentItem) ?: return@installHook
                register(mediaId, binding)
            })
            runtime.hookRegistrar.installHook(executeMethod, after = { chain, _ ->
                val binding = chain.thisObject ?: return@installHook
                val mediaId = bindingMediaIds[binding] ?: run {
                    if (unindexedCandidateBindings[binding] != null || hasPotentialContentFields(binding.javaClass)) {
                        indexUnmappedBindingOnExecute(binding)
                    } else {
                        null
                    }
                } ?: return@installHook
                val root = bindingRootViews[binding]?.get() ?: return@installHook
                if (!isRootVisible(root)) return@installHook
                val currentGen = generation(binding)
                val nowElapsed = SystemClock.elapsedRealtime()
                val lastCheck = steadyExecuteChecks[binding]
                if (lastCheck != null &&
                    lastCheck.mediaId == mediaId &&
                    lastCheck.bindGeneration == currentGen &&
                    nowElapsed - lastCheck.checkedAtElapsedMs < STEADY_EXECUTE_RECHECK_INTERVAL_MS
                ) {
                    return@installHook
                }
                steadyExecuteChecks[binding] = SteadyExecuteCheck(mediaId, currentGen, nowElapsed)
                invalidateOverwrittenAlias(binding, mediaId, root)
                postVisibleResolution(binding, mediaId)
            })
            ProviderLogger.info(
                "Apple Music 资料库精确重绑定 Hook 已安装: " +
                    "registration=${registrationMethod.name}, " +
                    "invalidate=${invalidateAllMethod?.name}, execute=${executeMethod.name}, " +
                    "setVariable=${setVariableMethod?.name}, titleVariable=$titleVariableId, " +
                    "subtitleVariable=$subtitleVariableId, constructor=true"
            )
        }.onFailure {
            invalidateAllMethod = null
            executePendingBindingsMethod = null
            setVariableMethod = null
            brClass = null
            titleVariableId = null
            subtitleVariableId = null
            resolvedVariableIds.clear()
            bindingBaseClass = null
            ProviderLogger.error("Apple Music 资料库精确重绑定 Hook 安装失败", it)
        }
    }

    fun installRecyclerHooks() {
        runCatching {
            val recyclerClass = recyclerViewClass
                ?: runtime.hookResolver.resolveClasses(
                    AppleMusicHookPoint.DATA_BINDING_RUNTIME_CLASSES
                ).first { resolved ->
                    resolved.target.runtimeMemberName(
                        AppleMusicRuntimeMember.DATA_BINDING_RUNTIME_ROLE
                    ) == "recycler"
                }.clazz.also { recyclerViewClass = it }
            val bindMethod = recyclerClass.declaredClasses.asSequence()
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull { method ->
                    val types = method.parameterTypes
                    method.returnType == Boolean::class.javaPrimitiveType &&
                        types.size == 4 &&
                        generateSequence(types[0]) { it.superclass }.any { holderType ->
                            holderType.declaredFields.any { field ->
                                View::class.java.isAssignableFrom(field.type)
                            }
                        } &&
                        types[1] == Int::class.javaPrimitiveType &&
                        types[2] == Int::class.javaPrimitiveType &&
                        types[3] == Long::class.javaPrimitiveType
                }
                ?.apply { isAccessible = true }
                ?: error("RecyclerView central bind method unavailable")
            runtime.hookRegistrar.installHook(
                bindMethod,
                before = { chain ->
                    val recycler = recyclerViewFromRecycler(chain.thisObject)
                    val adapter = recycler?.let {
                        runCatching { AppleReflection.call(it, "getAdapter") }.getOrNull()
                    }
                    val position = chain.args.getOrNull(1) as? Int ?: -1
                    val captureMetadata = !host.isAppleLyricsRecyclerAdapter(adapter)
                    val root = if (captureMetadata) {
                        chain.args.firstOrNull()?.let(::recyclerViewHolderItemView)
                    } else {
                        null
                    }
                    root?.let { bindingsByRoot[it]?.get() }?.let(::beginModelBind)
                    activeRecyclerBindCaptures.push(
                        RecyclerBindCapture(
                            adapter = adapter?.let(::WeakReference),
                            position = position,
                            root = root?.let(::WeakReference),
                            captureMetadata = captureMetadata,
                        )
                    )
                },
                after = { chain, result ->
                    val capture = activeRecyclerBindCaptures.pop()
                    if (result != true || capture == null || !capture.captureMetadata) {
                        return@installHook
                    }
                    val holder = chain.args.firstOrNull() ?: return@installHook
                    val root = capture.root?.get()
                        ?: recyclerViewHolderItemView(holder)
                        ?: return@installHook
                    captureBoundRoot(root)?.let(capture.mediaIds::add)
                    if (capture.mediaIds.isEmpty()) {
                        recyclerRootMediaIds.remove(root)
                        recyclerRootVisibleResolutionIds.remove(root)
                        return@installHook
                    }
                    registerGenericRecyclerBinding(capture, root)
                    root.postOnAnimation {
                        val visible = isRootVisible(root)
                        val mediaIds = recyclerRootMediaIds[root].orEmpty()
                        if (!shouldScheduleVisibleRecyclerMetadata(
                                previousMediaIds = recyclerRootVisibleResolutionIds[root],
                                currentMediaIds = mediaIds,
                                visible = visible,
                            )
                        ) return@postOnAnimation
                        recyclerRootVisibleResolutionIds[root] = mediaIds
                        // 整行的 ID 已包含 DataBinding 自身的 ID：先统一补全与标记可见，
                        // DataBinding 的可见解析不再对同一 ID 重复补全、重复同步请求范围。
                        AppleMainThreadCost.section("recycler_visible_enrich") {
                            host.enrichEntitiesForResolution(mediaIds)
                        }
                        AppleMainThreadCost.section("recycler_visible_mark") {
                            host.markMetadataVisible(mediaIds)
                        }
                        AppleMainThreadCost.section("recycler_visible_capture") {
                            captureBoundRoot(root, visible = true, alreadyMarkedVisible = true)
                        }
                        AppleMainThreadCost.section("recycler_visible_schedule") {
                            host.scheduleMetadataResolution(
                                mediaIds,
                                RequestPriority.VISIBLE,
                            )
                        }
                        if (AppleProviderEnvironment.diagnosticsEnabled) {
                            ProviderLogger.info(
                                "Apple Music 元数据链路: " +
                                    "seq=${host.nextMetadataTraceSequence()}, " +
                                    "event=generic_recycler_visible_request, " +
                                    "contentIds=$mediaIds, root=${root.javaClass.name}, " +
                                    "position=${capture.position}"
                            )
                        }
                    }
                },
            )
            ProviderLogger.info(
                "Apple Music RecyclerView 通用元数据绑定 Hook 已安装: " +
                    "class=${bindMethod.declaringClass.name}, method=${bindMethod.name}"
            )
        }.onFailure {
            ProviderLogger.error("Apple Music RecyclerView 通用元数据绑定 Hook 安装失败", it)
        }
    }

    fun isBindingInstance(candidate: Any): Boolean =
        bindingBaseClass?.isInstance(candidate) == true

    fun bindingFromHolder(holder: Any?): Any? {
        holder ?: return null
        val bindingClass = bindingBaseClass ?: return null
        val fields = bindingFieldsByHolderClass.computeIfAbsent(holder.javaClass) { clazz ->
            AppleReflection.hierarchyFields(clazz)
                .filter { field -> bindingClass.isAssignableFrom(field.type) }
                .take(1)
                .onEach { field -> runCatching { field.isAccessible = true } }
        }
        val field = fields.firstOrNull() ?: return null
        return runCatching { field.get(holder) }.getOrNull()
    }

    fun itemViewFromHolder(holder: Any?): View? =
        holder?.let(::recyclerViewHolderItemView)

    fun capture(binding: Any, root: View? = null) {
        if (root != null) {
            bindingRootViews[binding] = WeakReference(root)
            bindingsByRoot[root] = WeakReference(binding)
        }
        if (bindingMediaIds[binding] == null && (bindingBaseClass == null || hasPotentialContentFields(binding.javaClass))) {
            unindexedCandidateBindings.putIfAbsent(binding, generation(binding))
        }
    }

    fun beginModelBind(binding: Any) {
        val nextGeneration = synchronized(bindGenerations) {
            ((bindGenerations[binding] ?: 0L) + 1L).also { bindGenerations[binding] = it }
        }
        host.onBeginBindingModel(binding)
        appliedAliases.remove(binding)
        pendingRefreshes.remove(binding)
        steadyExecuteChecks.remove(binding)
        resolveMissGenerations.remove(binding)
        if (bindingBaseClass == null || hasPotentialContentFields(binding.javaClass)) {
            unindexedCandidateBindings[binding] = nextGeneration
        }
    }

    fun clearMediaId(binding: Any) {
        bindingMediaIds.remove(binding)
        steadyExecuteChecks.remove(binding)
        resolveMissGenerations.remove(binding)
        if (bindingBaseClass == null || hasPotentialContentFields(binding.javaClass)) {
            unindexedCandidateBindings[binding] = generation(binding)
        }
    }

    internal fun hasPotentialContentFields(bindingClass: Class<*>): Boolean =
        bindingContentFields.computeIfAbsent(bindingClass) {
            discoverBindingContentFields(it)
        }.isNotEmpty()

    internal fun linkModelToBinding(model: Any, binding: Any) {
        val bucket = synchronized(modelBindings) {
            modelBindings[model] ?: ConcurrentLinkedQueue<WeakReference<Any>>().also {
                modelBindings[model] = it
            }
        }
        var exists = false
        bucket.forEach { ref ->
            val target = ref.get()
            if (target == null) {
                bucket.remove(ref)
            } else if (target === binding) {
                exists = true
            }
        }
        if (!exists) bucket.add(WeakReference(binding))
    }

    internal fun indexUnmappedBindingOnExecute(binding: Any): String? {
        val fields = bindingContentFields.computeIfAbsent(binding.javaClass) {
            discoverBindingContentFields(it)
        }
        if (fields.isEmpty()) {
            unindexedCandidateBindings.remove(binding)
            return null
        }
        var anyNonNullField = false
        var candidateMediaId: String? = null
        var multipleMediaIds = false
        fields.forEach { field ->
            val value = runCatching { field.get(binding) }.getOrNull() ?: return@forEach
            anyNonNullField = true
            linkModelToBinding(value, binding)
            if (!multipleMediaIds) {
                val resolved = host.bindingCandidateMediaId(value)
                if (resolved != null) {
                    if (candidateMediaId == null) {
                        candidateMediaId = resolved
                    } else if (candidateMediaId != resolved) {
                        multipleMediaIds = true
                    }
                }
            }
        }
        val mediaId = if (multipleMediaIds) null else candidateMediaId
        if (mediaId != null) {
            register(mediaId, binding)
            return mediaId
        }
        if (anyNonNullField) {
            unindexedCandidateBindings.remove(binding)
        }
        return null
    }

    fun generation(binding: Any): Long = synchronized(bindGenerations) {
        bindGenerations[binding] ?: 0L
    }

    fun register(
        mediaId: String,
        binding: Any,
        originalResolutionMode: InAppOriginalResolutionMode =
            InAppOriginalResolutionMode.AFTER_LOCALIZED,
    ) {
        val previousMediaId = bindingMediaIds[binding]
        host.onBindingMediaIdChanged(binding, previousMediaId, mediaId)
        bindingMediaIds[binding] = mediaId
        resolveMissGenerations.remove(binding)
        unindexedCandidateBindings.remove(binding)
        if (previousMediaId != mediaId) {
            steadyExecuteChecks.remove(binding)
        }
        bindingRefs.add(mediaId, binding)
        val root = bindingRootViews[binding]?.get()
        if (root != null && isRootVisible(root)) {
            postVisibleResolution(binding, mediaId, originalResolutionMode)
        }
        if (AppleProviderEnvironment.diagnosticsEnabled) {
            ProviderLogger.info(
                "Apple Music 元数据链路: seq=${host.nextMetadataTraceSequence()}, " +
                    "event=data_binding_register, contentId=$mediaId, " +
                    "previousContentId=$previousMediaId, " +
                    "binding=${binding.javaClass.name}@${System.identityHashCode(binding)}, " +
                    "rootVisible=${root?.let(::isRootVisible) == true}, " +
                    "texts=${root?.let(::debugTextSnapshot)}"
            )
        }
    }

    fun mediaId(binding: Any): String? = bindingMediaIds[binding]

    fun root(binding: Any): View? = bindingRootViews[binding]?.get()

    fun appliedAlias(binding: Any): AppliedMetadataAlias? = appliedAliases[binding]

    fun rememberAppliedAlias(binding: Any, alias: AppliedMetadataAlias) {
        appliedAliases[binding] = alias
    }

    fun renderedTexts(binding: Any): List<String> =
        root(binding)?.let(::dataBindingRenderedTexts).orEmpty()

    fun renderedTexts(root: View): List<String> = dataBindingRenderedTexts(root)

    fun applyAliasVariables(
        binding: Any,
        values: DataBindingAliasValues,
    ): DataBindingVariableApplyResult {
        val setVariable = setVariableMethod
            ?: return DataBindingVariableApplyResult(false, false)
        fun setVariableValue(variableId: Int?, value: String?): Boolean {
            if (variableId == null || value.isNullOrBlank()) return false
            return runCatching { setVariable.invoke(binding, variableId, value) == true }
                .getOrDefault(false)
        }
        return DataBindingVariableApplyResult(
            titleApplied = setVariableValue(titleVariableId, values.title),
            subtitleApplied = setVariableValue(subtitleVariableId, values.subtitle),
        )
    }

    /** 按 BR 静态字段名写入单个绑定变量，字段缺失或布局未声明该变量时返回 false。 */
    fun applyVariableByName(
        binding: Any,
        variableName: String,
        value: Any?,
    ): Boolean {
        if (value == null) return false
        val setVariable = setVariableMethod ?: return false
        val variableId = resolveVariableId(variableName) ?: return false
        return runCatching { setVariable.invoke(binding, variableId, value) == true }
            .getOrDefault(false)
    }

    private fun resolveVariableId(variableName: String): Int? {
        when (variableName) {
            "title" -> titleVariableId?.let { return it }
            "subtitle" -> subtitleVariableId?.let { return it }
        }
        val clazz = brClass ?: return null
        val cached = resolvedVariableIds.computeIfAbsent(variableName) { name ->
            runCatching {
                clazz.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
            }.getOrDefault(-1)
        }
        return cached.takeIf { it >= 0 }
    }

    fun invalidate(binding: Any) {
        invalidateAllMethod?.invoke(binding)
    }

    fun executePending(binding: Any) {
        executePendingBindingsMethod?.invoke(binding)
    }

    fun isRootVisible(root: View): Boolean {
        if (
            !root.isAttachedToWindow || root.visibility != View.VISIBLE ||
            !root.isShown || root.width <= 0 || root.height <= 0
        ) return false
        val visibleRect = visibleRectScratch.get()!!
        return root.getGlobalVisibleRect(visibleRect) &&
            visibleRect.width() > 0 && visibleRect.height() > 0
    }

    fun recordCurrentRecyclerMediaId(mediaId: String): Boolean {
        val capture = activeRecyclerBindCaptures.current ?: return false
        if (!capture.captureMetadata) return false
        val normalized = mediaId.trim()
        if (normalized.isEmpty() || !normalized.all(Char::isDigit)) return false
        capture.mediaIds.add(normalized)
        return true
    }

    fun hasRefs(mediaId: String): Boolean =
        bindingRefs[mediaId]?.any { it.get() != null } == true

    fun refCount(mediaId: String): Int = bindingRefs[mediaId]?.count { it.get() != null } ?: 0

    fun hasVisibleExactConsumer(mediaId: String): Boolean =
        bindingRefs[mediaId]?.any { ref ->
            val binding = ref.get() ?: return@any false
            bindingMediaIds[binding] == mediaId &&
                bindingRootViews[binding]?.get()?.let(::isRootVisible) == true
        } == true

    fun hasGenericRecyclerRefs(mediaId: String): Boolean =
        genericRecyclerItemRefs[mediaId]?.any { ref ->
            val root = ref.root.get() ?: return@any false
            ref.adapter.get() != null && boundRootContainsMediaId(root, mediaId) &&
                isRootVisible(root)
        } == true

    fun refreshDataBindings(
        mediaId: String,
        alias: Alias? = null,
    ): Int {
        val surfaceRelevant = host.isCurrentSurfaceMediaId(mediaId)
        if (!shouldRefreshInAppSurface(surfaceRelevant, host.hasVisibleConsumer(mediaId))) return 0
        val invalidateAll = invalidateAllMethod ?: return 0
        val executePending = executePendingBindingsMethod
        val appliedAlias = alias?.let { AppliedMetadataAlias(mediaId, it) }
        val bindingCandidates = host.boundModelCandidates(mediaId)
        val targets = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        bindingRefs[mediaId]?.forEach { ref ->
            val binding = ref.get()
            if (binding == null) {
                bindingRefs[mediaId]?.remove(ref)
            } else if (
                shouldRefreshExactBoundTarget(
                    surfaceRelevant,
                    bindingMediaIds[binding] == mediaId,
                    bindingRootViews[binding]?.get()?.let(::isRootVisible) == true,
                ) && shouldScheduleDataBindingAliasRefresh(
                    appliedAliases[binding],
                    pendingRefreshes[binding]?.alias,
                    appliedAlias,
                )
            ) {
                targets.add(binding)
            }
        }
        if (bindingCandidates.isNotEmpty()) {
            val candidateSet = identityCandidateSet(bindingCandidates)
            fun considerCandidateBinding(binding: Any): Boolean {
                if (binding in targets) return true
                val bindingRoot = bindingRootViews[binding]?.get()
                val rootVisible = bindingRoot?.let(::isRootVisible) == true
                val existingMediaId = bindingMediaIds[binding]
                if (existingMediaId != null && existingMediaId != mediaId) {
                    val recentlyRecycled = appliedAliases[binding] == null &&
                        pendingRefreshes[binding] == null
                    if (!recentlyRecycled || (bindingRoot != null && !rootVisible)) {
                        return false
                    }
                }
                if (
                    !shouldRefreshExactBoundTarget(
                        surfaceRelevant,
                        true,
                        rootVisible,
                    ) || !shouldScheduleDataBindingAliasRefresh(
                        appliedAliases[binding],
                        pendingRefreshes[binding]?.alias,
                        appliedAlias,
                    )
                ) return true
                if (bindingReferencesAny(binding, candidateSet)) {
                    bindingMediaIds[binding] = mediaId
                    bindingRefs.add(mediaId, binding)
                    unindexedCandidateBindings.remove(binding)
                    targets.add(binding)
                    return true
                }
                return false
            }

            // 1) O(1) 反向索引：直接命中引用当前候选模型的绑定对象，避免遍历全应用绑定。
            bindingCandidates.forEach { candidate ->
                val bucket = synchronized(modelBindings) { modelBindings[candidate] } ?: return@forEach
                bucket.forEach { ref ->
                    val binding = ref.get()
                    if (binding == null) {
                        bucket.remove(ref)
                    } else {
                        considerCandidateBinding(binding)
                    }
                }
            }
            // 2) 仅兜底扫描尚在首次 executePendingBindings 前的少量未建索引绑定。
            val pendingUnindexed = unindexedCandidateBindings.keys()
            if (pendingUnindexed.isNotEmpty()) {
                pendingUnindexed.forEach { binding ->
                    considerCandidateBinding(binding)
                }
            }
        }
        if (AppleProviderEnvironment.diagnosticsEnabled && targets.isNotEmpty()) {
            val defaultValues = alias?.let { host.aliasValues(mediaId, it, null) }
            ProviderLogger.info(
                "Apple Music 元数据链路: seq=${host.nextMetadataTraceSequence()}, " +
                    "event=data_binding_refresh_targets, contentId=$mediaId, " +
                    "alias=${alias?.title}/${alias?.artist}/${alias?.album}, " +
                    "values=${defaultValues?.title}/${defaultValues?.subtitle}, " +
                    "directRefs=${bindingRefs[mediaId]?.size ?: 0}, " +
                    "candidates=${bindingCandidates.size}, targets=${targets.size}"
            )
        }
        targets.forEach { binding ->
            val bindGeneration = generation(binding)
            val pendingRefresh = appliedAlias?.let {
                PendingDataBindingRefresh(mediaId, it, bindGeneration)
            }
            val shouldPost = if (pendingRefresh == null) {
                true
            } else {
                synchronized(pendingRefreshes) {
                    if (!shouldScheduleDataBindingAliasRefresh(
                            appliedAliases[binding],
                            pendingRefreshes[binding]?.alias,
                            pendingRefresh.alias,
                        )
                    ) false else {
                        pendingRefreshes[binding] = pendingRefresh
                        true
                    }
                }
            }
            if (!shouldPost) return@forEach
            runtime.mainHandler.post {
                fun abandon() {
                    pendingRefresh?.let { clearPendingRefresh(binding, it) }
                }
                if (pendingRefresh != null && pendingRefreshes[binding] != pendingRefresh) {
                    return@post
                }
                if (
                    !isDataBindingRefreshCurrent(
                        bindingMediaIds[binding],
                        mediaId,
                        generation(binding),
                        bindGeneration,
                    ) || !shouldRefreshExactBoundTarget(
                        host.isCurrentSurfaceMediaId(mediaId),
                        true,
                        bindingRootViews[binding]?.get()?.let(::isRootVisible) == true,
                    )
                ) {
                    abandon()
                    return@post
                }
                val previousAppliedAlias = appliedAliases[binding]
                val root = bindingRootViews[binding]?.get()
                val values = AppleMainThreadCost.section("db_refresh_values") {
                    alias?.let { host.aliasValues(mediaId, it, binding) }
                }
                if (AppleProviderEnvironment.diagnosticsEnabled) AppleMainThreadCost.section("db_refresh_debug") {
                    ProviderLogger.info(
                        "Apple Music 元数据链路: seq=${host.nextMetadataTraceSequence()}, " +
                            "event=data_binding_apply_before, contentId=$mediaId, " +
                            "binding=${binding.javaClass.name}@${System.identityHashCode(binding)}, " +
                            "values=${values?.title}/${values?.subtitle}, " +
                            "texts=${root?.let(::debugTextSnapshot)}"
                    )
                }
                var refreshStrategy = DataBindingRefreshStrategy.FULL_INVALIDATE
                runCatching {
                    val variableResults = AppleMainThreadCost.section("db_refresh_variables") {
                        values?.let { applyAliasVariables(binding, it) }
                    }
                    refreshStrategy = dataBindingRefreshStrategy(
                        expectedTitle = values?.title,
                        expectedSubtitle = values?.subtitle,
                        titleApplied = variableResults?.titleApplied == true,
                        subtitleApplied = variableResults?.subtitleApplied == true,
                    )
                    if (
                        refreshStrategy == DataBindingRefreshStrategy.FULL_INVALIDATE &&
                        root != null &&
                        AppleMainThreadCost.section("db_refresh_rendered_check") {
                            dataBindingAlreadyRendered(
                                expectedTitle = values?.title,
                                expectedSubtitle = values?.subtitle,
                                renderedTexts = dataBindingRenderedTexts(root),
                            )
                        }
                    ) {
                        refreshStrategy = DataBindingRefreshStrategy.ALREADY_RENDERED
                    }
                    // 宿主自身的重绑定耗时，按策略分开记录。
                    AppleMainThreadCost.section(
                        if (refreshStrategy == DataBindingRefreshStrategy.FULL_INVALIDATE) {
                            "db_refresh_execute_full"
                        } else {
                            "db_refresh_execute_pending"
                        },
                    ) {
                        if (refreshStrategy == DataBindingRefreshStrategy.FULL_INVALIDATE) {
                            invalidateAll.invoke(binding)
                        }
                        executePending?.invoke(binding)
                    }
                    variableResults
                }.onSuccess { variableResults ->
                    if (bindingMediaIds[binding] == mediaId && generation(binding) == bindGeneration) {
                        appliedAlias?.let { appliedAliases[binding] = it }
                    }
                    abandon()
                    if (AppleProviderEnvironment.diagnosticsEnabled) AppleMainThreadCost.section("db_refresh_debug") {
                        ProviderLogger.info(
                            "Apple Music 元数据链路: seq=${host.nextMetadataTraceSequence()}, " +
                                "event=data_binding_rebind, contentId=$mediaId, " +
                                "binding=${binding.javaClass.name}, " +
                                "titleApplied=${variableResults?.titleApplied}, " +
                                "subtitleApplied=${variableResults?.subtitleApplied}, " +
                                "refreshStrategy=$refreshStrategy, " +
                                "texts=${root?.let(::debugTextSnapshot)}"
                        )
                    }
                }.onFailure {
                    abandon()
                    if (previousAppliedAlias == null) appliedAliases.remove(binding)
                    else appliedAliases[binding] = previousAppliedAlias
                    ProviderLogger.error(
                        "Apple Music 资料库精确重绑定失败: " +
                            "id=$mediaId, binding=${binding.javaClass.name}",
                        it,
                    )
                }
            }
        }
        return targets.size
    }

    fun refreshGenericRecyclerItems(mediaId: String): Int {
        if (!host.isRefreshableMediaId(mediaId)) return 0
        val refs = genericRecyclerItemRefs[mediaId] ?: return 0
        var targets = 0
        refs.forEach { ref ->
            val adapter = ref.adapter.get()
            val root = ref.root.get()
            if (
                adapter == null || root == null || !boundRootContainsMediaId(root, mediaId) ||
                !shouldRefreshExactBoundTarget(
                    host.isCurrentSurfaceMediaId(mediaId),
                    true,
                    isRootVisible(root),
                )
            ) {
                refs.remove(ref)
                return@forEach
            }
            targets += 1
            runtime.mainHandler.post {
                if (shouldRefreshExactBoundTarget(
                        host.isCurrentSurfaceMediaId(mediaId),
                        boundRootContainsMediaId(root, mediaId),
                        isRootVisible(root),
                    )
                ) {
                    runCatching {
                        val notifyMethod = profiledNotifyItemChanged
                        if (notifyMethod != null) {
                            notifyMethod.invoke(adapter, ref.position)
                        } else {
                            AppleReflection.call(adapter, "notifyItemChanged", ref.position)
                        }
                    }
                        .onFailure {
                            ProviderLogger.error(
                                "Apple Music RecyclerView 精确刷新失败: " +
                                    "id=$mediaId, position=${ref.position}",
                                it,
                            )
                        }
                }
            }
        }
        return targets
    }

    fun clearConfigurationState() {
        appliedAliases.clear()
        pendingRefreshes.clear()
        steadyExecuteChecks.clear()
        bindGenerations.clear()
        resolveMissGenerations.clear()
        recyclerRootVisibleResolutionIds.clear()
    }

}
