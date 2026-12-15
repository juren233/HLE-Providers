/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 */
package com.juren233.hle.providers.applemusic.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Original-DEX profile regression checks for Apple Music 7.1.0 (1635). */
class AppleMusic7101635ProfileRegressionTest {
    private val version = AppleMusicVersion("7.1.0", 1635L)
    private val previous = AppleMusicVersion("7.1.0-beta", 1631L)

    @Test
    fun `1635 has its own exact profile and neighbours stay unmatched`() {
        assertEquals("am-7.1.0-1635", AppleMusicHookProfiles.profileFor(version)?.id)
        assertEquals("am-7.1.0-beta-1631", AppleMusicHookProfiles.profileFor(previous)?.id)
        assertNull(AppleMusicHookProfiles.profileFor(AppleMusicVersion("7.1.0", 1634L)))
        assertNull(AppleMusicHookProfiles.profileFor(AppleMusicVersion("7.1.0", 1636L)))
        assertTrue(AppleMusicHookProfiles.profileFor(version)!!.settingsDataCategoryHasNoSimGate)
    }

    @Test
    fun `1635 keeps every hook point populated and overrides renamed classes and methods`() {
        AppleMusicHookPoint.entries.forEach { point ->
            assertTrue(
                "Missing 1635 target for $point",
                AppleMusicHookProfiles.exactTargets(version, point).isNotEmpty() ||
                    AppleMusicHookProfiles.exactTargets(previous, point).isEmpty(),
            )
        }

        val themeCreate = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.ACTIVITY_THEME_CREATE,
        ).single()
        assertEquals("B0", themeCreate.runtimeMemberName(AppleMusicRuntimeMember.ACTIVITY_THEME_MODE_FIELD))
        assertEquals(
            "ew0\$a",
            AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.THEME_MODE_EMIT).single().className,
        )

        val cookieJar = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.LYRICS_COOKIE_JAR,
        ).single()
        assertEquals("inc", cookieJar.className)
        assertEquals("b", cookieJar.methodName)
        assertEquals(listOf("pd9"), cookieJar.parameterTypeNames)

        val actionSheet = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.IN_APP_ACTION_SHEET_BINDING,
        ).single()
        assertEquals("r1a", actionSheet.className)

        val songBinding = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.PLAYER_SONG_BINDING_EXECUTE,
        ).single()
        assertEquals("or4", songBinding.className)
        assertEquals("f0", songBinding.runtimeMemberName(AppleMusicRuntimeMember.PLAYER_SONG_BINDING_PLAYBACK_ITEM_FIELD))
        assertEquals("X", songBinding.runtimeMemberName(AppleMusicRuntimeMember.PLAYER_SONG_BINDING_LYRICS_BUTTON_FIELD))

        val lyricsUi = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.LYRICS_UI_ON_CREATE_VIEW,
        ).single()
        assertEquals("e0", lyricsUi.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_BINDING_FIELD))
        assertEquals("X", lyricsUi.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_BINDING_RECYCLER_FIELD))
        assertEquals("g0", lyricsUi.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_ADAPTER_FIELD))
        assertEquals("f1", lyricsUi.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_VIEW_MODEL_FIELD))
        val lyricsUiContracts = lyricsUi.contract?.requiredFieldContracts().orEmpty()
        assertEquals(listOf("yj8", "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel"),
            lyricsUiContracts.map(RequireFieldOfType::fieldTypeClassName))
        assertEquals(listOf("e0", "f1"), lyricsUiContracts.map(RequireFieldOfType::fieldName))

        val executors = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.MEDIA_API_CATALOG_REQUEST_EXECUTOR,
        )
        assertEquals(listOf("gnc", "gnc", "qwc", "qwc", "gmc", "gmc", "wwc"), executors.map(AppleMusicHookTarget::className))
        assertEquals(listOf("c", "d", "b", "a", "d", "e", "a"), executors.map(AppleMusicHookTarget::methodName))

        val collectionModels = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.COLLECTION_SURFACE_CLASSES,
        )
        assertEquals("eo", collectionModels[4].className)
        assertEquals("hi3", collectionModels[6].className)
        assertEquals("ln3", collectionModels[7].className)
        assertEquals("L", collectionModels[7].runtimeMemberName(AppleMusicRuntimeMember.COLLECTION_PLAYLIST_TITLE_FIELD))
        assertEquals("M", collectionModels[7].runtimeMemberName(AppleMusicRuntimeMember.COLLECTION_PLAYLIST_SUBTITLE_FIELD))

        val artistModels = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.ARTIST_SURFACE_CLASSES,
        ).drop(4)
        assertEquals(listOf("nwk", "x59"), artistModels.map(AppleMusicHookTarget::className))
        assertEquals(
            listOf("a", "a"),
            artistModels.map { it.runtimeMemberName(AppleMusicRuntimeMember.ARTIST_MODEL_BIND_METHOD) },
        )
        assertEquals("K", artistModels[0].runtimeMemberName(AppleMusicRuntimeMember.ARTIST_TOP_SONG_TITLE_FIELD))
        assertEquals("M", artistModels[0].runtimeMemberName(AppleMusicRuntimeMember.ARTIST_TOP_SONG_SUBTITLE_FIELD))
        assertEquals("H", artistModels[0].runtimeMemberName(AppleMusicRuntimeMember.ARTIST_TOP_SONG_CAPTION_FIELD))
        assertEquals("x", artistModels[1].runtimeMemberName(AppleMusicRuntimeMember.ARTIST_HEADER_TITLE_FIELD))

        assertEquals(15, AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.BROWSE_COMPOSE_ITEM).size)
        assertEquals("ho3", AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.ALBUM_COMPOSE_ROW).single().className)
        assertEquals("eqm", AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.LYRICS_SHARE_RENDERED_IMAGE).single().className)
        assertEquals(
            "w4f",
            AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.LYRICS_SHARE_RENDERED_IMAGE).single()
                .runtimeMemberName(AppleMusicRuntimeMember.LYRICS_SHARE_RESULT_CLASS),
        )

        val listenNowModel = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.LISTEN_NOW_MODEL).single()
        assertEquals("zwk", listenNowModel.className)
        assertEquals("O", listenNowModel.runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_MODEL_TITLE_FIELD))
        assertEquals("P", listenNowModel.runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_MODEL_SUBTITLE_FIELD))
        val listenNowRequiredFields = listenNowModel.contract?.requiredFieldContracts().orEmpty()
        assertEquals(
            listOf("com.apple.android.music.listennow.ListenNowEpoxyController\$r0"),
            listenNowRequiredFields.map(RequireFieldOfType::fieldTypeClassName),
        )

        assertEquals(
            listOf("pfg", "qfg", "ywk", "bxk", "crk"),
            AppleMusicHookProfiles.exactTargets(
                version,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_MODELS,
            ).map(AppleMusicHookTarget::className),
        )
        val headers = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.LISTEN_NOW_SECTION_HEADER_MODEL,
        )
        assertEquals(listOf("pme", "pme"), headers.map(AppleMusicHookTarget::className))
        assertEquals(listOf("I", "H"), headers.map(AppleMusicHookTarget::methodName))
        assertEquals("l", headers[0].runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_HEADER_TITLE_FIELD))
        assertEquals("x", headers[0].runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_HEADER_SUBTITLE_FIELD))
        assertEquals(listOf("af7", "androidx.databinding.ViewDataBinding"), headers[1].parameterTypeNames)
    }

    @Test
    fun `1631 does not borrow from the newer 1635 profile and 1635 tries itself first`() {
        val point = AppleMusicHookPoint.COMPOSE_NEVER_EQUAL_POLICY
        assertEquals("t54", AppleMusicHookProfiles.candidates(version, point).first().className)
        assertEquals("zke", AppleMusicHookProfiles.candidates(previous, point).first().className)
        assertTrue(
            AppleMusicHookProfiles.candidates(previous, point).none { it.className == "t54" },
        )
        val listenNowPoint = AppleMusicHookPoint.LISTEN_NOW_MODEL
        assertEquals("zwk", AppleMusicHookProfiles.candidates(version, listenNowPoint).first().className)
        assertEquals("xvk", AppleMusicHookProfiles.candidates(previous, listenNowPoint).first().className)
        assertTrue(
            AppleMusicHookProfiles.candidates(previous, listenNowPoint).none { it.className == "zwk" },
        )
    }
}
