/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import java.lang.ref.WeakReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleListenNowHooksTest {

    @Test
    fun `refreshes when Apple restores stale text for an applied alias`() {
        val alias = listenNowAlias()

        assertTrue(
            shouldRefreshListenNowDataBindingAlias(
                appliedAlias = alias,
                requestedAlias = alias,
                expectedTitle = "盗作",
                expectedSubtitle = "ヨルシカ",
                renderedTexts = listOf("Plagiarism", "Yorushika"),
            )
        )
    }

    @Test
    fun `skips refresh while an applied alias is still rendered`() {
        val alias = listenNowAlias()

        assertFalse(
            shouldRefreshListenNowDataBindingAlias(
                appliedAlias = alias,
                requestedAlias = alias,
                expectedTitle = "盗作",
                expectedSubtitle = "ヨルシカ",
                renderedTexts = listOf("盗作", "ヨルシカ"),
            )
        )
    }

    @Test
    fun `model build state accepts only the first exact catalog id`() {
        val entity = Any()
        val liveData = Any()
        val state = InAppListenNowModelBuildState(
            entity = WeakReference(entity),
            liveData = WeakReference(liveData),
            builderKey = listenNowBuilderKey(),
            initialCatalogId = null,
            builtAlias = null,
        )

        assertTrue(state.assignCatalogId("1722205323"))
        assertFalse(state.assignCatalogId("1519740112"))
        assertEquals("1722205323", state.catalogId)
        assertTrue(state.entity.get() === entity)
        assertTrue(state.liveData.get() === liveData)
    }

    @Test
    fun `artwork values normalize empty strings arrays and duplicates`() {
        assertEquals(emptyList<String>(), normalizedInAppArtworkValueUrls(null))
        assertEquals(emptyList<String>(), normalizedInAppArtworkValueUrls(emptyArray<String>()))
        assertEquals(
            listOf("https://example.test/cover.jpg"),
            normalizedInAppArtworkValueUrls(
                arrayOf(
                    "  https://example.test/cover.jpg  ",
                    null,
                    "",
                    "https://example.test/cover.jpg",
                )
            ),
        )
        assertEquals(
            listOf("https://example.test/single.jpg"),
            normalizedInAppArtworkValueUrls("  https://example.test/single.jpg "),
        )
    }

    @Test
    fun `skips a repeated lookup only for the matching non-empty seeded value`() {
        assertTrue(
            shouldSkipInAppListenNowArtworkLookup(
                keyMatches = true,
                currentUrls = listOf("https://example.test/cover.jpg"),
                seededUrls = listOf("https://example.test/cover.jpg"),
            )
        )
        assertFalse(
            shouldSkipInAppListenNowArtworkLookup(
                keyMatches = false,
                currentUrls = listOf("https://example.test/cover.jpg"),
                seededUrls = listOf("https://example.test/cover.jpg"),
            )
        )
        assertFalse(
            shouldSkipInAppListenNowArtworkLookup(
                keyMatches = true,
                currentUrls = emptyList(),
                seededUrls = listOf("https://example.test/cover.jpg"),
            )
        )
        assertFalse(
            shouldSkipInAppListenNowArtworkLookup(
                keyMatches = true,
                currentUrls = listOf("https://example.test/current.jpg"),
                seededUrls = listOf("https://example.test/seeded.jpg"),
            )
        )
        assertFalse(
            shouldSkipInAppListenNowArtworkLookup(
                keyMatches = true,
                currentUrls = listOf("https://example.test/cover.jpg"),
                seededUrls = emptyList(),
            )
        )
    }

    @Test
    fun `keeps the builder identity across the delegate id namespace change`() {
        val builderKey = listenNowBuilderKey()
        val delegateKey = builderKey.copy(id = "1722205323")

        assertEquals(
            builderKey,
            preferredInAppListenNowArtworkKey(
                builderKey = builderKey,
                delegateKey = delegateKey,
            ),
        )
        assertEquals(
            delegateKey,
            preferredInAppListenNowArtworkKey(
                builderKey = null,
                delegateKey = delegateKey,
            ),
        )
    }

    @Test
    fun `maps a local library id only through the exact card LiveData`() {
        val liveData = Any()
        val builderKey = listenNowBuilderKey()

        assertEquals(
            "1722205323",
            listenNowCatalogIdForExactCard(
                builderLiveData = liveData,
                delegateLiveData = liveData,
                builderKey = builderKey,
                delegateKey = builderKey.copy(id = "1722205323"),
            ),
        )
    }

    @Test
    fun `rejects a catalog mapping from another card instance`() {
        val builderKey = listenNowBuilderKey()

        assertNull(
            listenNowCatalogIdForExactCard(
                builderLiveData = Any(),
                delegateLiveData = Any(),
                builderKey = builderKey,
                delegateKey = builderKey.copy(id = "1722205323"),
            )
        )
    }

    @Test
    fun `rejects mismatched card identity and conflicting catalog ids`() {
        val liveData = Any()
        val builderKey = listenNowBuilderKey()
        val delegateKey = builderKey.copy(id = "1722205323")

        assertNull(
            listenNowCatalogIdForExactCard(
                builderLiveData = liveData,
                delegateLiveData = liveData,
                builderKey = null,
                delegateKey = delegateKey,
            )
        )
        assertNull(
            listenNowCatalogIdForExactCard(
                builderLiveData = liveData,
                delegateLiveData = liveData,
                builderKey = builderKey,
                delegateKey = null,
            )
        )
        listOf(
            delegateKey.copy(persistentId = delegateKey.persistentId + 1L),
            delegateKey.copy(contentType = 4),
            delegateKey.copy(artworkIdentity = "another-artwork-token"),
            delegateKey.copy(id = "l.not-a-catalog-id"),
        ).forEach { mismatchedDelegate ->
            assertNull(
                listenNowCatalogIdForExactCard(
                    builderLiveData = liveData,
                    delegateLiveData = liveData,
                    builderKey = builderKey,
                    delegateKey = mismatchedDelegate,
                )
            )
        }
        assertNull(
            listenNowCatalogIdForExactCard(
                builderLiveData = liveData,
                delegateLiveData = liveData,
                builderKey = builderKey.copy(id = "1519740112"),
                delegateKey = delegateKey,
            )
        )
    }

    @Test
    fun `preserves spans when transforming section header title and skips unchanged text`() {
        val chevronSpan = Any()
        val prefixSpan = Any()
        val spans = listOf(
            PreservedSpanSpec(span = prefixSpan, start = 0, end = 4, flags = 33),
            PreservedSpanSpec(span = chevronSpan, start = 5, end = 6, flags = 18),
        )

        val changed = buildTransformedSpannedText(
            originalText = "精選歌單\u00a0\u00a0",
            spans = spans,
        ) { text -> text.replace("精選歌單", "精选歌单") }
        assertEquals("精选歌单\u00a0\u00a0", changed?.text)
        assertEquals(
            listOf(
                PreservedSpanSpec(span = prefixSpan, start = 0, end = 4, flags = 33),
                PreservedSpanSpec(span = chevronSpan, start = 5, end = 6, flags = 18),
            ),
            changed?.spans,
        )

        // 若转换导致总长度变化，尾部附着的箭头 ImageSpan 仍应贴合新文本末尾
        val lengthChanged = buildTransformedSpannedText(
            originalText = "精選\u00a0\u00a0",
            spans = listOf(PreservedSpanSpec(span = chevronSpan, start = 3, end = 4, flags = 18)),
        ) { "精选歌单\u00a0\u00a0" }
        assertEquals("精选歌单\u00a0\u00a0", lengthChanged?.text)
        assertEquals(
            listOf(PreservedSpanSpec(span = chevronSpan, start = 5, end = 6, flags = 18)),
            lengthChanged?.spans,
        )

        // 文本未变化时返回 null，避免无意义重绑
        assertNull(
            buildTransformedSpannedText(
                originalText = "精选歌单\u00a0\u00a0",
                spans = spans,
            ) { it }
        )
        assertNull(transformListenNowSectionHeaderTitle(null) { "ignored" })
        assertEquals("精选歌单", transformListenNowSectionHeaderTitle("精選歌單") { "精选歌单" })
        assertNull(transformListenNowSectionHeaderTitle("精选歌单") { it })
        assertEquals("为你推荐", transformListenNowSectionHeaderSubtitle("為你推薦") { "为你推荐" })
        assertNull(transformListenNowSectionHeaderSubtitle("为你推荐") { it })
        assertNull(transformListenNowSectionHeaderSubtitle("") { "x" })
    }

    private class DummyExtraModel(
        @JvmField val title: String?,
        @JvmField val subtitle: String?,
        @JvmField val explanation: String?,
        @JvmField val notes: String?,
    )

    @Test
    fun `collectListenNowModelTextTransforms skips title and subtitle when alias scheduled and keeps extra fields`() {
        val model = DummyExtraModel(
            title = "繁體歌名",
            subtitle = "繁體歌手",
            explanation = "編輯精選推薦",
            notes = "專屬筆記",
        )
        val specs = listOf(
            ExtraListenNowTextFieldSpec("title", DummyExtraModel::class.java.getDeclaredField("title")),
            ExtraListenNowTextFieldSpec("subtitle", DummyExtraModel::class.java.getDeclaredField("subtitle")),
            ExtraListenNowTextFieldSpec("explanation", DummyExtraModel::class.java.getDeclaredField("explanation")),
            ExtraListenNowTextFieldSpec("notes", DummyExtraModel::class.java.getDeclaredField("notes")),
        )
        val toSimple: (String) -> String = { text ->
            text.replace("繁體", "繁体").replace("編輯精選推薦", "编辑精选推荐").replace("專屬筆記", "专属笔记")
        }

        val withAlias = collectListenNowModelTextTransforms(
            model = model,
            fieldSpecs = specs,
            skipTitleAndSubtitle = true,
            transform = toSimple,
        )
        assertEquals(
            listOf("explanation" to "编辑精选推荐", "notes" to "专属笔记"),
            withAlias,
        )

        val withoutAlias = collectListenNowModelTextTransforms(
            model = model,
            fieldSpecs = specs,
            skipTitleAndSubtitle = false,
            transform = toSimple,
        )
        assertEquals(
            listOf(
                "title" to "繁体歌名",
                "subtitle" to "繁体歌手",
                "explanation" to "编辑精选推荐",
                "notes" to "专属笔记",
            ),
            withoutAlias,
        )

        val unchanged = collectListenNowModelTextTransforms(
            model = DummyExtraModel("简体", "简体", "简体", null),
            fieldSpecs = specs,
            skipTitleAndSubtitle = false,
            transform = { it },
        )
        assertEquals(emptyList<Pair<String, String>>(), unchanged)
    }

    private fun listenNowAlias(): AppliedMetadataAlias = AppliedMetadataAlias(
        mediaId = "1519740112",
        alias = Alias(
            title = "盗作",
            artist = "ヨルシカ",
            album = "盗作",
            language = "ja-JP",
        ),
    )

    private fun listenNowBuilderKey(): InAppListenNowArtworkContinuityKey =
        InAppListenNowArtworkContinuityKey(
            id = "l.AgkTCQ8",
            persistentId = 7_598_459_202_544_610_309L,
            contentType = 3,
            artworkIdentity = "shared-artwork-token",
        )
}
