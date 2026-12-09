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
    }

    @Test
    fun `1629 does not borrow from the newer 1631 profile and 1631 tries itself first`() {
        val point = AppleMusicHookPoint.COMPOSE_NEVER_EQUAL_POLICY
        assertEquals("zke", AppleMusicHookProfiles.candidates(version, point).first().className)
        assertEquals("ake", AppleMusicHookProfiles.candidates(previous, point).first().className)
        assertTrue(
            AppleMusicHookProfiles.candidates(previous, point).none { it.className == "zke" },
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
}
