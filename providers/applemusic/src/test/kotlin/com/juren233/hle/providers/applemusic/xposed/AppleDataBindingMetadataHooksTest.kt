/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import android.graphics.drawable.Drawable
import android.util.SparseIntArray
import android.view.View
import android.widget.TextView
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class AppleDataBindingMetadataHooksTest {

    @Test
    fun `carousel holder keeps every captured song id`() {
        assertEquals(
            linkedSetOf("1797266719", "1559632900", "1559632901", "1643823927"),
            normalizedRecyclerBindingMediaIds(
                listOf(
                    "1797266719",
                    "1559632900",
                    "1559632901",
                    "1643823927",
                    "1797266719",
                    "",
                    "not-a-catalog-id",
                )
            ),
        )
    }

    @Test
    fun `carousel holder never registers a structural recycler refresh`() {
        assertFalse(
            shouldRegisterGenericRecyclerRefresh(
                mediaIds = linkedSetOf(
                    "1797266719",
                    "1559632900",
                    "1559632901",
                    "1643823927",
                ),
                dataBindingMediaId = null,
                blockMultiItemStructuralRefresh = true,
            )
        )
    }

    @Test
    fun `other carousel holders retain their existing recycler refresh fallback`() {
        assertTrue(
            shouldRegisterGenericRecyclerRefresh(
                mediaIds = linkedSetOf("1797266719", "1559632900"),
                dataBindingMediaId = null,
                blockMultiItemStructuralRefresh = false,
            )
        )
    }

    @Test
    fun `single song binding uses direct binding refresh instead of recycler rebuild`() {
        assertFalse(
            shouldRegisterGenericRecyclerRefresh(
                mediaIds = setOf("1505498782"),
                dataBindingMediaId = "1505498782",
                blockMultiItemStructuralRefresh = false,
            )
        )
    }

    @Test
    fun `single unbound recycler row retains precise item refresh fallback`() {
        assertTrue(
            shouldRegisterGenericRecyclerRefresh(
                mediaIds = setOf("1505498782"),
                dataBindingMediaId = null,
                blockMultiItemStructuralRefresh = false,
            )
        )
    }

    @Test
    fun `visible recycler metadata skips empty hidden and repeated bindings`() {
        val mediaIds = setOf("1505498782")

        assertFalse(
            shouldScheduleVisibleRecyclerMetadata(
                previousMediaIds = null,
                currentMediaIds = emptySet(),
                visible = true,
            )
        )
        assertFalse(
            shouldScheduleVisibleRecyclerMetadata(
                previousMediaIds = null,
                currentMediaIds = mediaIds,
                visible = false,
            )
        )
        assertFalse(
            shouldScheduleVisibleRecyclerMetadata(
                previousMediaIds = mediaIds,
                currentMediaIds = mediaIds,
                visible = true,
            )
        )
        assertTrue(
            shouldScheduleVisibleRecyclerMetadata(
                previousMediaIds = mediaIds,
                currentMediaIds = setOf("1519740112"),
                visible = true,
            )
        )
    }

    @Test
    fun `pending data binding alias suppresses duplicate queued refreshes`() {
        val requested = AppliedMetadataAlias(
            mediaId = "1445886021",
            alias = Alias(
                title = "Come Back to Me",
                artist = "宇多田ヒカル",
                album = "This Is the One",
                language = "ja-JP",
            ),
        )

        assertFalse(
            shouldScheduleDataBindingAliasRefresh(
                appliedAlias = null,
                pendingAlias = requested,
                requestedAlias = requested,
            )
        )
        assertFalse(
            shouldScheduleDataBindingAliasRefresh(
                appliedAlias = requested,
                pendingAlias = null,
                requestedAlias = requested,
            )
        )
        assertTrue(
            shouldScheduleDataBindingAliasRefresh(
                appliedAlias = requested,
                pendingAlias = null,
                requestedAlias = requested.copy(artist = "Utada"),
            )
        )
    }

    @Test
    fun `already rendered album header skips another binding refresh`() {
        assertTrue(
            dataBindingAliasAlreadyRendered(
                expectedTitle = "Pre: Prema",
                expectedSubtitle = "藤井 風",
                renderedTexts = listOf("Pre: Prema", "藤井 風 · 2025年"),
            )
        )
    }

    @Test
    fun `album header still refreshes when only its artist is stale`() {
        assertFalse(
            dataBindingAliasAlreadyRendered(
                expectedTitle = "Pre: Prema",
                expectedSubtitle = "藤井 風",
                renderedTexts = listOf("Pre: Prema", "藤井风 · 2025年"),
            )
        )
    }

    @Test
    fun `data binding refresh is rejected after the card targets another item`() {
        assertFalse(
            isDataBindingRefreshCurrent(
                currentMediaId = "l.AgkTCQ8",
                requestedMediaId = "1648875799",
                currentBindGeneration = 12L,
                scheduledBindGeneration = 12L,
            )
        )
    }

    @Test
    fun `data binding refresh is rejected after another bind generation starts`() {
        assertFalse(
            isDataBindingRefreshCurrent(
                currentMediaId = "1648875799",
                requestedMediaId = "1648875799",
                currentBindGeneration = 13L,
                scheduledBindGeneration = 12L,
            )
        )
    }

    @Test
    fun `data binding refresh remains valid for the same item and generation`() {
        assertTrue(
            isDataBindingRefreshCurrent(
                currentMediaId = "1648875799",
                requestedMediaId = "1648875799",
                currentBindGeneration = 12L,
                scheduledBindGeneration = 12L,
            )
        )
    }

    @Test
    fun `successful data binding variables do not invalidate the full header`() {
        assertEquals(
            DataBindingRefreshStrategy.VARIABLES_ONLY,
            dataBindingRefreshStrategy(
                expectedTitle = "Pre: Prema",
                expectedSubtitle = "藤井 風",
                titleApplied = true,
                subtitleApplied = true,
            ),
        )
    }

    @Test
    fun `missing data binding variable keeps the structural refresh fallback`() {
        assertEquals(
            DataBindingRefreshStrategy.FULL_INVALIDATE,
            dataBindingRefreshStrategy(
                expectedTitle = "Pre: Prema",
                expectedSubtitle = "藤井 風",
                titleApplied = true,
                subtitleApplied = false,
            ),
        )
        assertEquals(
            DataBindingRefreshStrategy.FULL_INVALIDATE,
            dataBindingRefreshStrategy(
                expectedTitle = null,
                expectedSubtitle = null,
                titleApplied = false,
                subtitleApplied = false,
            ),
        )
    }

    @Test
    fun `already rendered requires title and non-blank subtitle on screen`() {
        val rendered = listOf("D.D. (Original)", "Abel Tesfaye")
        assertTrue(dataBindingAlreadyRendered("D.D. (Original)", "Abel Tesfaye", rendered))
        assertTrue(dataBindingAlreadyRendered(" D.D. (Original) ", null, rendered))
        assertTrue(dataBindingAlreadyRendered("D.D. (Original)", "", rendered))
        assertFalse(dataBindingAlreadyRendered("D.D. (Original)", "The Weeknd", rendered))
        assertFalse(dataBindingAlreadyRendered("Six Feet Under", "Abel Tesfaye", rendered))
        assertFalse(dataBindingAlreadyRendered(null, "Abel Tesfaye", rendered))
        assertFalse(dataBindingAlreadyRendered("D.D. (Original)", "Abel Tesfaye", emptyList()))
    }

    private open class FakeBindingBase
    private class FakeNestedBinding : FakeBindingBase()
    private class FakeMediaEntity
    private class FakeUiOnlyBinding : FakeBindingBase() {
        @Suppress("unused")
        var label: String = "plain"
    }

    private class FakeModelBinding(
        @Suppress("unused")
        var model: FakeMediaEntity? = null,
    ) : FakeBindingBase()

    @Test
    fun `potential binding content field type excludes ui primitives and nested bindings`() {
        assertTrue(isPotentialBindingContentFieldType(FakeMediaEntity::class.java, FakeBindingBase::class.java))
        assertTrue(isPotentialBindingContentFieldType(Any::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(View::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(TextView::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(String::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(CharSequence::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(Drawable::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(View.OnClickListener::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(SparseIntArray::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(FakeNestedBinding::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(Array<String>::class.java, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(Int::class.javaPrimitiveType!!, FakeBindingBase::class.java))
        assertFalse(isPotentialBindingContentFieldType(java.lang.Long::class.java, FakeBindingBase::class.java))
    }

    @Test
    fun `reverse index skips ui-only bindings, indexes model bindings on execute, and re-arms on recycle`() {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
            isAccessible = true
            get(null) as Unsafe
        }
        val runtime = unsafe.allocateInstance(AppleMusicProviderRuntime::class.java) as AppleMusicProviderRuntime
        var mappedCandidate: Any? = null
        val host = Proxy.newProxyInstance(
            AppleDataBindingMetadataHost::class.java.classLoader,
            arrayOf(AppleDataBindingMetadataHost::class.java),
        ) { _, method, args ->
            when (method.name) {
                "bindingCandidateMediaId" -> if (args?.firstOrNull() === mappedCandidate) "1682457852" else null
                "originalResolutionMode" -> InAppOriginalResolutionMode.AFTER_LOCALIZED
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Long.TYPE -> 0L
                    List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
        } as AppleDataBindingMetadataHost

        val hooks = AppleDataBindingMetadataHooks(runtime, host).apply {
            bindingBaseClass = FakeBindingBase::class.java
        }

        // UI-only layouts with no potential model fields never enter unindexedCandidateBindings.
        val uiOnly = FakeUiOnlyBinding()
        hooks.capture(uiOnly)
        assertNull(hooks.unindexedCandidateBindings[uiOnly])

        // Model-carrying binding enters unindexedCandidateBindings until indexed on execute.
        val entity = FakeMediaEntity()
        val binding = FakeModelBinding(model = entity)
        hooks.capture(binding)
        assertEquals(0L, hooks.unindexedCandidateBindings[binding])

        // Even before mediaId is known, execute indexes model -> binding and removes from unindexed fallback set.
        assertNull(hooks.indexUnmappedBindingOnExecute(binding))
        assertNull(hooks.unindexedCandidateBindings[binding])
        assertTrue(hooks.modelBindings[entity]?.any { it.get() === binding } == true)

        // Recycling via beginModelBind re-arms the binding for the new bind generation.
        hooks.beginModelBind(binding)
        assertEquals(1L, hooks.unindexedCandidateBindings[binding])

        // When candidate mediaId is known, execute registers the binding directly and prunes unindexed set.
        mappedCandidate = entity
        assertEquals("1682457852", hooks.indexUnmappedBindingOnExecute(binding))
        assertEquals("1682457852", hooks.mediaId(binding))
        assertNull(hooks.unindexedCandidateBindings[binding])
        assertTrue(hooks.hasRefs("1682457852"))
    }
}
