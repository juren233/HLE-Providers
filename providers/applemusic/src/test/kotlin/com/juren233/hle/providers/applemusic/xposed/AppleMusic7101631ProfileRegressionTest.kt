/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 */
package com.juren233.hle.providers.applemusic.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Original-DEX profile regression checks for Apple Music 7.1.0-beta (1631). */
class AppleMusic7101631ProfileRegressionTest {
    private val version = AppleMusicVersion("7.1.0-beta", 1631L)
    private val previous = AppleMusicVersion("7.1.0-beta", 1629L)

    @Test
    fun `1631 has its own exact profile and neighbours stay unmatched`() {
        assertEquals("am-7.1.0-beta-1631", AppleMusicHookProfiles.profileFor(version)?.id)
        assertEquals("am-7.1.0-beta-1629", AppleMusicHookProfiles.profileFor(previous)?.id)
        assertNull(AppleMusicHookProfiles.profileFor(AppleMusicVersion("7.1.0-beta", 1630L)))
        assertNull(AppleMusicHookProfiles.profileFor(AppleMusicVersion("7.1.0-beta", 1632L)))
        assertTrue(AppleMusicHookProfiles.profileFor(version)!!.settingsDataCategoryHasNoSimGate)
    }

    @Test
    fun `1631 keeps every hook point populated and overrides renamed classes and methods`() {
        AppleMusicHookPoint.entries.forEach { point ->
            assertTrue(
                "Missing 1631 target for $point",
                AppleMusicHookProfiles.exactTargets(version, point).isNotEmpty() ||
                    AppleMusicHookProfiles.exactTargets(previous, point).isEmpty(),
            )
        }

        val cookieJar = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.LYRICS_COOKIE_JAR,
        ).single()
        assertEquals("y36", cookieJar.className)
        assertEquals("c", cookieJar.methodName)
        assertEquals(listOf("od9"), cookieJar.parameterTypeNames)

        val actionSheet = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.IN_APP_ACTION_SHEET_BINDING,
        ).single()
        assertEquals("o1a", actionSheet.className)

        val executors = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.MEDIA_API_CATALOG_REQUEST_EXECUTOR,
        )
        assertEquals(listOf("snc", "snc", "exc", "exc", "ue6", "ue6", "kxc"), executors.map(AppleMusicHookTarget::className))
        assertEquals(listOf("c", "d", "i", "h", "d", "e", "a"), executors.map(AppleMusicHookTarget::methodName))
        assertEquals(listOf("lvk", "w59"), AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.ARTIST_SURFACE_CLASSES,
        ).drop(4).map(AppleMusicHookTarget::className))
        assertEquals(
            listOf("b", "b"),
            AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.ARTIST_SURFACE_CLASSES)
                .drop(4)
                .map { it.runtimeMemberName(AppleMusicRuntimeMember.ARTIST_MODEL_BIND_METHOD) },
        )
        assertEquals(15, AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.BROWSE_COMPOSE_ITEM).size)
        assertEquals("no3", AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.ALBUM_COMPOSE_ROW).single().className)
        assertEquals("vpm", AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.LYRICS_SHARE_RENDERED_IMAGE).single().className)
        val listenNowModel = AppleMusicHookProfiles.exactTargets(version, AppleMusicHookPoint.LISTEN_NOW_MODEL).single()
        assertEquals("xvk", listenNowModel.className)
        assertEquals("R", listenNowModel.runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_MODEL_TITLE_FIELD))
        assertEquals("S", listenNowModel.runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_MODEL_SUBTITLE_FIELD))
        val listenNowRequiredFields = listenNowModel.contract?.requiredFieldContracts().orEmpty()
        assertEquals(
            listOf("com.apple.android.music.listennow.ListenNowEpoxyController\$r0"),
            listenNowRequiredFields.map(RequireFieldOfType::fieldTypeClassName),
        )
        assertTrue(
            listenNowRequiredFields.none {
                it.fieldTypeClassName == "com.apple.android.music.listennow.ListenNowEpoxyController\$R"
            },
        )

        assertEquals(
            listOf(
                "com.apple.android.music.listennow.ListenNowEpoxyController\$y",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$c0",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$m",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$n0",
                "com.apple.android.music.listennow.ListenNowEpoxyController\$x0",
            ),
            AppleMusicHookProfiles.exactTargets(
                version,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_BOUND_LISTENERS,
            ).map(AppleMusicHookTarget::className),
        )
        assertEquals(
            listOf("kgg", "lgg", "wvk", "zvk", "eqk"),
            AppleMusicHookProfiles.exactTargets(
                version,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_MODELS,
            ).map(AppleMusicHookTarget::className),
        )
        val headers = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.LISTEN_NOW_SECTION_HEADER_MODEL,
        )
        assertEquals(listOf("jne", "jne"), headers.map(AppleMusicHookTarget::className))
        assertEquals(listOf("I", "H"), headers.map(AppleMusicHookTarget::methodName))
        assertEquals("l", headers[0].runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_HEADER_TITLE_FIELD))
        assertEquals("x", headers[0].runtimeMemberName(AppleMusicRuntimeMember.LISTEN_NOW_HEADER_SUBTITLE_FIELD))

        val playlist = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.PLAYLIST_ENTITY_CLASS,
        ).single()
        assertEquals("com.apple.android.music.mediaapi.models.Playlist", playlist.className)
        assertEquals(
            "catalogId",
            playlist.runtimeMemberName(AppleMusicRuntimeMember.PLAYLIST_CATALOG_ID_METHOD),
        )
        val mediaApiHolder = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.MEDIA_API_REPOSITORY_HOLDER_CLASS,
        ).single()
        assertEquals(
            "getCuratorName",
            mediaApiHolder.runtimeMemberName(AppleMusicRuntimeMember.CATALOG_ATTRIBUTES_CURATOR_NAME_METHOD),
        )
    }

    @Test
    fun `1629 does not borrow from the newer 1631 profile and 1631 tries itself first`() {
        val point = AppleMusicHookPoint.COMPOSE_NEVER_EQUAL_POLICY
        assertEquals("zke", AppleMusicHookProfiles.candidates(version, point).first().className)
        assertEquals("ake", AppleMusicHookProfiles.candidates(previous, point).first().className)
        assertTrue(
            AppleMusicHookProfiles.candidates(previous, point).none { it.className == "zke" },
        )
        assertTrue(
            AppleMusicHookProfiles.exactTargets(
                previous,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_BOUND_LISTENERS,
            ).isEmpty(),
        )
        assertTrue(
            AppleMusicHookProfiles.exactTargets(
                previous,
                AppleMusicHookPoint.LISTEN_NOW_EXTRA_MODELS,
            ).isEmpty(),
        )
        assertTrue(
            AppleMusicHookProfiles.exactTargets(
                previous,
                AppleMusicHookPoint.LISTEN_NOW_SECTION_HEADER_MODEL,
            ).isEmpty(),
        )
        assertTrue(
            AppleMusicHookProfiles.exactTargets(
                previous,
                AppleMusicHookPoint.LISTEN_NOW_MODEL,
            ).single().runtimeMemberNames.isEmpty(),
        )
    }

    private class EmptyPolicy

    private class LegacySinglePolicy {
        companion object {
            @JvmField
            val singleton = LegacySinglePolicy()
        }
    }

    private class DualPolicy(private val label: String) {
        override fun toString(): String = label

        companion object {
            @JvmField
            val real = DualPolicy("NeverEqualPolicy")

            @JvmField
            val merged = DualPolicy("zke@2")
        }
    }

    private class AmbiguousDualPolicy {
        companion object {
            @JvmField
            val first = AmbiguousDualPolicy()

            @JvmField
            val second = AmbiguousDualPolicy()
        }
    }

    @Test
    fun `resolveComposeNeverEqualPolicySingleton handles single, dual, and empty policy classes`() {
        assertNull(resolveComposeNeverEqualPolicySingleton(EmptyPolicy::class.java))
        assertSame(LegacySinglePolicy.singleton, resolveComposeNeverEqualPolicySingleton(LegacySinglePolicy::class.java))
        assertSame(DualPolicy.real, resolveComposeNeverEqualPolicySingleton(DualPolicy::class.java))
        assertNull(resolveComposeNeverEqualPolicySingleton(AmbiguousDualPolicy::class.java))
    }

    private class FakeListenNowCallbackR0

    private class FakeListenNowCallbackLegacyR

    private class FakeListenNowModelWithR0 {
        @JvmField
        val l = FakeListenNowCallbackR0()
    }

    private class FakeListenNowModelWithLegacyR {
        @JvmField
        val l = FakeListenNowCallbackLegacyR()
    }

    @Test
    fun `1631 listen now model contract passes with r0 field and rejects legacy R field`() {
        val target = AppleMusicHookProfiles.exactTargets(
            version,
            AppleMusicHookPoint.LISTEN_NOW_MODEL,
        ).single()
        val lookup: (String) -> Class<*> = { name ->
            when (name) {
                "com.apple.android.music.listennow.ListenNowEpoxyController\$r0" ->
                    FakeListenNowCallbackR0::class.java
                "com.apple.android.music.listennow.ListenNowEpoxyController\$R" ->
                    FakeListenNowCallbackLegacyR::class.java
                else -> throw ClassNotFoundException(name)
            }
        }

        val passed = AppleMusicHookContracts.validate(
            HookContractContext(
                hookPoint = AppleMusicHookPoint.LISTEN_NOW_MODEL,
                target = target,
                clazz = FakeListenNowModelWithR0::class.java,
                method = null,
                classLookup = lookup,
            ),
        )
        assertTrue(passed is ContractResult.Passed)

        val rejected = AppleMusicHookContracts.validate(
            HookContractContext(
                hookPoint = AppleMusicHookPoint.LISTEN_NOW_MODEL,
                target = target,
                clazz = FakeListenNowModelWithLegacyR::class.java,
                method = null,
                classLookup = lookup,
            ),
        )
        assertTrue(rejected is ContractResult.Rejected)
        assertTrue((rejected as ContractResult.Rejected).reason.contains("ListenNowEpoxyController\$r0"))
    }
}
