/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 */
package com.juren233.hle.providers.applemusic.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Original 1629 DEX descriptors, not JADX display names; APK checks run in AppleMusicProfileBinaryTest. */
class AppleMusic7101629ProfileRegressionTest {
    private val version = AppleMusicVersion("7.1.0-beta", 1629L)
    private val previous = AppleMusicVersion("7.0.3", 1626L)
    private val music = "com.apple.android.music"
    private fun target(point: AppleMusicHookPoint, version: AppleMusicVersion = this.version) =
        AppleMusicHookProfiles.exactTargets(version, point).single()
    private fun targets(point: AppleMusicHookPoint, version: AppleMusicVersion = this.version) =
        AppleMusicHookProfiles.exactTargets(version, point)

    @Test
    fun `1629 has an isolated profile covering every 1626 group`() {
        assertEquals("am-7.1.0-beta-1629", AppleMusicHookProfiles.profileFor(version)?.id)
        assertEquals("am-7.0.3-1626", AppleMusicHookProfiles.profileFor(previous)?.id)
        assertNull(AppleMusicHookProfiles.profileFor(AppleMusicVersion("7.1.0-beta", 1628L)))
        assertNull(AppleMusicHookProfiles.profileFor(AppleMusicVersion("7.1.0-beta", 1630L)))
        assertTrue(AppleMusicHookProfiles.profileFor(version)!!.settingsDataCategoryHasNoSimGate)
        AppleMusicHookPoint.entries.forEach { point ->
            val old = targets(point, previous).size
            val expected = if (point == AppleMusicHookPoint.BROWSE_COMPOSE_ITEM) 14 else old
            assertEquals("Unexpected target count: $point", expected, targets(point).size)
        }
    }

    @Test
    fun `1629 flattened names and structural changes do not overwrite 1626 targets`() {
        assertEquals("z0.n", target(AppleMusicHookPoint.BROWSE_COMPOSER_SCOPE, previous).className)
        assertEquals("g", target(AppleMusicHookPoint.APPLE_CUSTOM_TEXT_VIEW, previous)
            .runtimeMemberName(AppleMusicRuntimeMember.CUSTOM_TEXT_VIEW_FUTURE_RESOLVE_METHOD))
        assertEquals(
            "$music.mediaapi.repository.MediaApiRepository\$SearchSessionType",
            target(AppleMusicHookPoint.RADIO_SEARCH_SESSION, previous)
                .runtimeMemberName(AppleMusicRuntimeMember.RADIO_SEARCH_SESSION_KIND_CLASS),
        )
        assertEquals("l0", target(AppleMusicHookPoint.LYRICS_UI_ON_CREATE_VIEW, previous)
            .runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_BINDING_FIELD))
    }

    @Test
    fun `inlined CustomTextView future resolver and 2-arg radio search session are modeled`() {
        val custom = target(AppleMusicHookPoint.APPLE_CUSTOM_TEXT_VIEW)
        assertNull(custom.runtimeMemberNameOrNull(AppleMusicRuntimeMember.CUSTOM_TEXT_VIEW_FUTURE_RESOLVE_METHOD))

        val session = target(AppleMusicHookPoint.RADIO_SEARCH_SESSION)
        assertNull(session.runtimeMemberNameOrNull(AppleMusicRuntimeMember.RADIO_SEARCH_SESSION_KIND_CLASS))
        assertNull(session.runtimeMemberNameOrNull(AppleMusicRuntimeMember.RADIO_SEARCH_SESSION_KIND_FIELD))
        assertEquals("ukc", session.runtimeMemberName(AppleMusicRuntimeMember.RADIO_SEARCH_MEDIA_API_CLASS))
        assertEquals("z05", session.runtimeMemberName(AppleMusicRuntimeMember.RADIO_SEARCH_SCOPE_CLASS))
    }

    @Test
    fun `compose runtime, browse lockups, and catalog executors match 1629 DEX`() {
        val observe = target(AppleMusicHookPoint.COMPOSE_OBSERVE_AS_STATE)
        assertEquals("pt6", observe.className)
        assertEquals("b", observe.methodName)
        assertEquals(listOf("hzb", "y84"), observe.parameterTypeNames)
        assertEquals("sce", observe.returnTypeName)
        assertEquals(
            listOf("fy1", "vme", "k3h", "tpi", "oni", "y4h", "y81", "zm3", "cqg", "tif", "swj", "rzd", "yj4", "dth"),
            targets(AppleMusicHookPoint.BROWSE_COMPOSE_ITEM).map { it.className },
        )
        assertEquals("ao3", target(AppleMusicHookPoint.ALBUM_COMPOSE_ROW).className)
        assertEquals(
            listOf("h3e", "bql", "fsl", "apl", "dtk", "zol", "opl", "int",
                "boolean", "arl", "brl", "wm8", "kn8", "kn8", "y84", "int"),
            target(AppleMusicHookPoint.ALBUM_COMPOSE_ROW).parameterTypeNames,
        )
        assertEquals(
            listOf("nmc#c", "nmc#d", "qvc#b", "qvc#a", "plc#d", "plc#e", "wvc#a"),
            targets(AppleMusicHookPoint.MEDIA_API_CATALOG_REQUEST_EXECUTOR).map { "${it.className}#${it.methodName}" },
        )
        assertEquals("java.util.Map", targets(AppleMusicHookPoint.MEDIA_API_CATALOG_REQUEST_EXECUTOR)[1].parameterTypeNames!![4])
    }

    @Test
    fun `lyrics UI, bindings, queue, listen now, and surfaces match 1629 DEX`() {
        val ui = target(AppleMusicHookPoint.LYRICS_UI_ON_CREATE_VIEW)
        assertEquals("h0", ui.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_BINDING_FIELD))
        assertEquals("a0", ui.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_BINDING_RECYCLER_FIELD))
        assertEquals("j0", ui.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_ADAPTER_FIELD))
        assertEquals("i1", ui.runtimeMemberName(AppleMusicRuntimeMember.LYRICS_UI_VIEW_MODEL_FIELD))
        assertEquals(listOf("hja", "nuf"), targets(AppleMusicHookPoint.LYRICS_RECYCLER_ADAPTER).map { it.className })
        assertEquals("cr4", target(AppleMusicHookPoint.PLAYER_SONG_BINDING_EXECUTE).className)
        assertEquals("k", target(AppleMusicHookPoint.PLAYER_SONG_BINDING_EXECUTE).methodName)
        assertEquals("i0", target(AppleMusicHookPoint.PLAYER_SONG_BINDING_EXECUTE)
            .runtimeMemberName(AppleMusicRuntimeMember.PLAYER_SONG_BINDING_PLAYBACK_ITEM_FIELD))
        assertEquals("a0", target(AppleMusicHookPoint.PLAYER_SONG_BINDING_EXECUTE)
            .runtimeMemberName(AppleMusicRuntimeMember.PLAYER_SONG_BINDING_LYRICS_BUTTON_FIELD))
        assertEquals("yke", target(AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_SUBMIT).className)
        assertEquals("w", target(AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_SUBMIT).methodName)
        assertEquals("K", target(AppleMusicHookPoint.IN_APP_QUEUE_ADAPTER_SUBMIT)
            .runtimeMemberName(AppleMusicRuntimeMember.MEDIA3_METADATA_BUNDLE_FIELD))
        assertEquals("fvk", target(AppleMusicHookPoint.LISTEN_NOW_MODEL).className)
        assertEquals("buildStandardSwoosh\$lambda\$1", target(AppleMusicHookPoint.LISTEN_NOW_MODEL_BUILDER).methodName)
        assertEquals("en3", targets(AppleMusicHookPoint.COLLECTION_SURFACE_CLASSES)[7].className)
        assertEquals("P", targets(AppleMusicHookPoint.COLLECTION_SURFACE_CLASSES)[7]
            .runtimeMemberName(AppleMusicRuntimeMember.COLLECTION_PLAYLIST_SUBTITLE_FIELD))
        assertEquals(listOf("tuk", "l49"), targets(AppleMusicHookPoint.ARTIST_SURFACE_CLASSES).drop(4).map { it.className })
    }

    @Test
    fun `1626 does not borrow from 1629 and 1629 tries itself first`() {
        val point = AppleMusicHookPoint.COMPOSE_NEVER_EQUAL_POLICY
        assertEquals("ake", AppleMusicHookProfiles.candidates(version, point).first().className)
        assertEquals("z0.v0", AppleMusicHookProfiles.candidates(previous, point).first().className)
        assertTrue(AppleMusicHookProfiles.candidates(previous, point).none { it.className == "ake" })
    }
}
