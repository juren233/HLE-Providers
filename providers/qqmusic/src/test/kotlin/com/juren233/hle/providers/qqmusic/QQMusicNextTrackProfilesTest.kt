/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.qqmusic

import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexMethodQueryValidator
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexTypeReference
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderDexTypeSource
import com.juren233.hyperlyricsenhanced.provider.OfficialProviderMethodTarget
import com.tencent.qqmusicplayerprocess.songinfo.definition.ID3
import com.tencent.qqmusicplayerprocess.songinfo.module.extension.BasicSongPro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QQMusicNextTrackProfilesTest {
    @Test
    fun `uses exact original DEX identifiers for QQ Music 20 6 5 8`() {
        val profile = QQMusicNextTrackProfiles.resolve(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.6.5.8",
            7228L,
        )!!

        assertEquals("com.tencent.qqmusic", profile.packageName)
        assertEquals("com.tencent.qqmusic.common.player.d", profile.managerClassName)
        assertEquals("z", profile.singletonMethodName)
        assertEquals("M", profile.currentSongMethodName)
        assertEquals("E", profile.nextSongMethodName)
        assertEquals("com.tencent.qqmusicplayerprocess.songinfo.SongInfo", profile.songInfoClassName)
        assertEquals("D2", profile.songIdMethodName)
        assertEquals("f3", profile.songTitleMethodName)
        assertEquals("R3", profile.songArtistMethodName)
    }

    @Test
    fun `uses exact original DEX identifiers for QQ Music 20 7 5 8`() {
        val profile = QQMusicNextTrackProfiles.resolve(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.7.5.8",
            7308L,
        )!!

        assertEquals("com.tencent.qqmusic", profile.packageName)
        assertEquals("com.tencent.qqmusic.common.player.d", profile.managerClassName)
        assertEquals("B", profile.singletonMethodName)
        assertEquals("O", profile.currentSongMethodName)
        assertEquals("G", profile.nextSongMethodName)
        assertEquals("com.tencent.qqmusicplayerprocess.songinfo.SongInfo", profile.songInfoClassName)
        assertEquals("I2", profile.songIdMethodName)
        assertEquals("j3", profile.songTitleMethodName)
        assertEquals("W3", profile.songArtistMethodName)
    }

    @Test
    fun `uses exact original DEX identifiers for QQ Music 20 9 8 8`() {
        val profile = QQMusicNextTrackProfiles.resolve(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.9.8.8",
            7608L,
        )!!

        assertEquals("com.tencent.qqmusic", profile.packageName)
        assertEquals("com.tencent.qqmusic.common.player.d", profile.managerClassName)
        assertEquals("B", profile.singletonMethodName)
        assertEquals("O", profile.currentSongMethodName)
        assertEquals("G", profile.nextSongMethodName)
        assertEquals("com.tencent.qqmusicplayerprocess.songinfo.SongInfo", profile.songInfoClassName)
        assertEquals("I2", profile.songIdMethodName)
        assertEquals("r3", profile.songTitleMethodName)
        assertEquals("g4", profile.songArtistMethodName)

        val queries = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.9.8.8",
            7608L,
        )!!
        assertEquals(6, queries.size)
        assertTrue(queries.all { it.cacheKey.startsWith("qqmusic-mobile-") && it.cacheKey.endsWith("-v5") })
        assertEquals(
            listOf("B", "O", "G", "I2", "r3", "g4"),
            queries.map { it.preferredTarget?.methodName },
        )
        assertEquals(
            listOf(
                "com.tencent.qqmusic.common.player.d",
                "com.tencent.qqmusic.common.player.d",
                "com.tencent.qqmusic.common.player.d",
                "com.tencent.qqmusicplayerprocess.songinfo.SongInfo",
                "com.tencent.qqmusicplayerprocess.songinfo.SongInfo",
                "com.tencent.qqmusicplayerprocess.songinfo.SongInfo",
            ),
            queries.map { it.preferredTarget?.className },
        )
        assertTrue(queries[0].requiredStrings.isEmpty())
        assertTrue(queries.none { it.preferredTarget != null && it.requiredCallerMethodNames.isNotEmpty() })
    }

    @Test
    fun `uses exact original DEX identifiers for QQ Music HD 6 12 0 5`() {
        val profile = QQMusicNextTrackProfiles.resolve(
            QQMusicRuntimePlan.HD_PACKAGE,
            "6.12.0.5",
            6_120_005L,
        )!!

        assertEquals("com.tencent.qqmusicpad", profile.packageName)
        assertEquals(
            "com.tencent.qqmusic.qplayer.core.player.MusicPlayerHelper",
            profile.managerClassName,
        )
        assertEquals("a0", profile.singletonMethodName)
        assertEquals("l0", profile.currentSongMethodName)
        assertEquals("g0", profile.nextSongMethodName)
        assertEquals("com.tencent.qqmusic.openapisdk.model.SongInfo", profile.songInfoClassName)
        assertEquals("getSongId", profile.songIdMethodName)
        assertEquals("getSongName", profile.songTitleMethodName)
        assertEquals("getSingerName", profile.songArtistMethodName)
    }

    @Test
    fun `uses exact original DEX identifiers for Xiaomi Music 4 44 0 9`() {
        val profile = QQMusicNextTrackProfiles.resolve(
            QQMusicRuntimePlan.MIUI_PACKAGE,
            "4.44.0.9",
            4_440_009L,
        )!!

        assertEquals("com.miui.player", profile.packageName)
        assertEquals(
            "com.tencent.qqmusicsdk.protocol.MusicPlayer",
            profile.managerClassName,
        )
        assertEquals("getInstance", profile.singletonMethodName)
        assertEquals("getCurSong", profile.currentSongMethodName)
        assertEquals("getNextSong", profile.nextSongMethodName)
        assertEquals(
            "com.tencent.qqmusicsdk.protocol.SongInfomation",
            profile.songInfoClassName,
        )
        assertEquals("getId", profile.songIdMethodName)
        assertEquals("getName", profile.songTitleMethodName)
        assertEquals("getSingerName", profile.songArtistMethodName)
    }

    @Test
    fun `builds package specific query keys and HD caller semantics`() {
        val mobile = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.6.5.8",
            7228L,
        )!!
        val hd = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.HD_PACKAGE,
            "6.12.0.5",
            6_120_005L,
        )!!

        assertTrue(mobile.all { it.cacheKey.startsWith("qqmusic-mobile-") })
        assertTrue(hd.all { it.cacheKey.startsWith("qqmusic-hd-") })
        assertTrue(mobile.all { it.cacheKey.endsWith("-v5") })
        assertTrue(hd.all { it.cacheKey.endsWith("-v4") })
        assertEquals(listOf("getCurrentSongInfo"), hd[1].requiredCallerMethodNames)
        assertEquals(listOf("getNextSongInfo"), hd[2].requiredCallerMethodNames)
        assertEquals(
            listOf("Lcom/tencent/qqmusic/openapisdk/model/SongInfo;->getSongId()J"),
            hd[1].forbiddenInvokedMethodDescriptors,
        )
        assertNull(hd[1].preferredTarget)
        assertNull(hd[2].preferredTarget)
        assertTrue(hd.none {
            it.preferredTarget != null && it.requiredCallerMethodNames.isNotEmpty()
        })
    }

    @Test
    fun `unknown versions keep the nearest verified template for the same package family`() {
        val mobile = QQMusicNextTrackProfiles.resolve(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.6.5.9",
            7229L,
        )
        val hd = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.HD_PACKAGE,
            "6.13.0.0",
            6_130_000L,
        )
        val miui = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.MIUI_PACKAGE,
            "4.45.0.0",
            4_450_000L,
        )

        assertNotNull(mobile)
        assertEquals(QQMusicRuntimePlan.MOBILE_PACKAGE, mobile?.packageName)
        assertNotNull(hd)
        assertTrue(hd!!.all { it.cacheKey.startsWith("qqmusic-hd-") })
        assertEquals(
            listOf("Lcom/tencent/qqmusic/openapisdk/model/SongInfo;->getSongId()J"),
            hd[1].forbiddenInvokedMethodDescriptors,
        )
        assertNotNull(miui)
        assertTrue(miui!!.all { it.cacheKey.startsWith("qqmusic-miui-") })
        assertNull(miui[0].declaringClassNamePrefix)
        assertEquals(
            "com.tencent.qqmusicsdk.protocol.MusicPlayer",
            miui[0].declaringClassName,
        )
        assertTrue(miui[1].requiredInvokedMethodNames.isEmpty())
        assertTrue(miui[2].requiredInvokedMethodNames.isEmpty())
        assertNotNull(miui[1].preferredTarget)
        assertNotNull(miui[2].preferredTarget)
    }

    @Test
    fun `does not reuse a template across package families`() {
        val mobile = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "6.12.0.5",
            6_120_005L,
        )
        assertNotNull(mobile)
        assertTrue(mobile!!.all { it.cacheKey.startsWith("qqmusic-mobile-") })
        assertTrue(mobile.none { it.cacheKey.startsWith("qqmusic-hd-") })
        assertNull(
            QQMusicNextTrackResolver.queries(
                "com.example.music",
                "6.12.0.5",
                6_120_005L,
            )
        )
    }

    @Test
    fun `parses song metadata from shortMessage fallback format`() {
        val sample = "1 id = 509076686 name = Die With A Smile singer = Lady Gaga/Bruno Mars tmpPlayKey = O4M0003FFvMu0tMeku.mgg enableTuningEffect = false tuningEffectJson = "
        val snapshot = QQMusicNextTrackResolver.parseShortMessageText(sample)
        assertNotNull(snapshot)
        assertEquals("509076686", snapshot?.id)
        assertEquals("Die With A Smile", snapshot?.title)
        assertEquals("Lady Gaga/Bruno Mars", snapshot?.artist)
    }

    @Test
    fun `unknown mobile version omits preferredTarget and uses verified two-step DexKit anchors`() {
        val queries = QQMusicNextTrackResolver.queries(
            QQMusicRuntimePlan.MOBILE_PACKAGE,
            "20.10.0.0",
            7700L,
        )!!

        assertEquals(5, queries.size)
        assertTrue(queries.all { it.preferredTarget == null })
        assertTrue(queries.all { it.cacheKey.startsWith("qqmusic-mobile-") && it.cacheKey.endsWith("-v5") })

        // 0: playerAnchor (d.m0)
        assertEquals("qqmusic-mobile-player-anchor-v5", queries[0].cacheKey)
        assertEquals("com.tencent.qqmusic.common.player.", queries[0].declaringClassNamePrefix)
        assertEquals(listOf("MusicPlayerHelper CAN'T use in Play Process"), queries[0].requiredStrings)
        assertEquals(emptyList<String>(), queries[0].parameterTypeNames)
        assertEquals("void", queries[0].returnTypeName)
        assertEquals(false, queries[0].isStatic)

        // 1: singleton (d.B) chained via DECLARING_CLASS of anchor
        assertEquals("qqmusic-mobile-player-singleton-v5", queries[1].cacheKey)
        assertEquals(
            OfficialProviderDexTypeReference(
                "qqmusic-mobile-player-anchor-v5",
                OfficialProviderDexTypeSource.DECLARING_CLASS,
            ),
            queries[1].declaringClassReference,
        )
        assertNull(queries[1].declaringClassName)
        assertTrue(queries[1].requiredStrings.isEmpty())
        assertEquals(emptyList<String>(), queries[1].parameterTypeNames)
        assertTrue(queries[1].returnTypeMatchesDeclaringClass)
        assertEquals(true, queries[1].isStatic)

        // 2: currentSong (d.O)
        assertEquals("qqmusic-mobile-current-song-v5", queries[2].cacheKey)
        assertEquals(listOf("getPlaySong"), queries[2].requiredInvokedMethodNames)
        assertEquals("com.tencent.qqmusicplayerprocess.songinfo.SongInfo", queries[2].returnTypeName)
        assertEquals(false, queries[2].isStatic)

        // 3: nextSong (d.G)
        assertEquals("qqmusic-mobile-next-song-v5", queries[3].cacheKey)
        assertEquals(listOf("getNextSong"), queries[3].requiredInvokedMethodNames)
        assertEquals(
            OfficialProviderDexTypeReference(
                "qqmusic-mobile-current-song-v5",
                OfficialProviderDexTypeSource.RETURN_TYPE,
            ),
            queries[3].returnTypeReference,
        )
        assertEquals(false, queries[3].isStatic)

        // 4: songTitle (SongInfo.r3)
        assertEquals("qqmusic-mobile-song-title-v5", queries[4].cacheKey)
        assertEquals(listOf("shortMessage", "toString"), queries[4].requiredCallerMethodNames)
        assertEquals(emptyList<String>(), queries[4].parameterTypeNames)
        assertEquals("java.lang.String", queries[4].returnTypeName)
        assertEquals(false, queries[4].isStatic)
    }

    @Test
    fun `resolver resolves tracks through exact six-method reflection path`() {
        val managerClass = FakePlayerManager::class.java.name
        val songClass = FakeSongInfo::class.java.name
        val targets = listOf(
            OfficialProviderMethodTarget(managerClass, "B", emptyList(), managerClass, isStatic = true),
            OfficialProviderMethodTarget(managerClass, "O", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(managerClass, "G", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(songClass, "I2", emptyList(), "long", isStatic = false),
            OfficialProviderMethodTarget(songClass, "r3", emptyList(), "java.lang.String", isStatic = false),
            OfficialProviderMethodTarget(songClass, "g4", emptyList(), "java.lang.String", isStatic = false),
        )
        val resolver = QQMusicNextTrackResolver.create(javaClass.classLoader!!, targets)
        val snapshot = resolver.resolve()!!

        assertEquals("1001", snapshot.current.id)
        assertEquals("七里香", snapshot.current.title)
        assertEquals("周杰伦", snapshot.current.artist)
        assertEquals("2002", snapshot.next?.id)
        assertEquals("Blank Space", snapshot.next?.title)
        assertEquals("泰勒·斯威夫特", snapshot.next?.artist)
    }

    @Test
    fun `resolver unknown five-method path uses field b, shortMessage, and ID3 without splitting artist dots`() {
        val managerClass = FakePlayerManager::class.java.name
        val songClass = FakeSongInfo::class.java.name
        val targets = listOf(
            OfficialProviderMethodTarget(managerClass, "m0", emptyList(), "void", isStatic = false),
            OfficialProviderMethodTarget(managerClass, "B", emptyList(), managerClass, isStatic = true),
            OfficialProviderMethodTarget(managerClass, "O", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(managerClass, "G", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(songClass, "r3", emptyList(), "java.lang.String", isStatic = false),
        )
        val resolver = QQMusicNextTrackResolver.create(javaClass.classLoader!!, targets)
        val snapshot = resolver.resolve()!!

        // Current: ID3 strips "·叶惠美" from h4()
        assertEquals("1001", snapshot.current.id)
        assertEquals("七里香", snapshot.current.title)
        assertEquals("周杰伦", snapshot.current.artist)

        // Next: artist contains "·" ("泰勒·斯威夫特"), album "1989" is cleanly stripped via ID3
        assertEquals("2002", snapshot.next?.id)
        assertEquals("Blank Space", snapshot.next?.title)
        assertEquals("泰勒·斯威夫特", snapshot.next?.artist)
    }

    @Test
    fun `resolver unknown five-method path falls back to shortMessage when BasicSongPro and field b are absent`() {
        val managerClass = LegacyFallbackManager::class.java.name
        val songClass = MinimalSongInfo::class.java.name
        val targets = listOf(
            OfficialProviderMethodTarget(managerClass, "m0", emptyList(), "void", isStatic = false),
            OfficialProviderMethodTarget(managerClass, "B", emptyList(), managerClass, isStatic = true),
            OfficialProviderMethodTarget(managerClass, "O", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(managerClass, "G", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(songClass, "r3", emptyList(), "java.lang.String", isStatic = false),
        )
        val resolver = QQMusicNextTrackResolver.create(javaClass.classLoader!!, targets)
        val snapshot = resolver.resolve()!!

        assertEquals("3003", snapshot.current.id)
        assertEquals("稻香", snapshot.current.title)
        assertEquals("周杰伦", snapshot.current.artist)
        assertEquals("4004", snapshot.next?.id)
        assertEquals("Love Story", snapshot.next?.title)
        assertEquals("泰勒·斯威夫特", snapshot.next?.artist)
    }

    @Test
    fun `unknown five-method path prefers shortMessage id over field b and falls back to field b when shortMessage fails`() {
        val managerClass = DriftedIdManager::class.java.name
        val songClass = DriftedIdSongInfo::class.java.name
        val targets = listOf(
            OfficialProviderMethodTarget(managerClass, "m0", emptyList(), "void", isStatic = false),
            OfficialProviderMethodTarget(managerClass, "B", emptyList(), managerClass, isStatic = true),
            OfficialProviderMethodTarget(managerClass, "O", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(managerClass, "G", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(songClass, "r3", emptyList(), "java.lang.String", isStatic = false),
        )
        val resolver = QQMusicNextTrackResolver.create(javaClass.classLoader!!, targets)
        val snapshot = resolver.resolve()!!

        // current: shortMessage id (5005) overrides drifted field b (9999)
        assertEquals("5005", snapshot.current.id)
        assertEquals("晴天", snapshot.current.title)
        assertEquals("周杰伦", snapshot.current.artist)

        // next: shortMessage unavailable, falls back to field b (6006) and ID3 artist
        assertEquals("6006", snapshot.next?.id)
        assertEquals("夜曲", snapshot.next?.title)
        assertEquals("周杰伦", snapshot.next?.artist)
    }

    @Test
    fun `ID3 toString boundary handles album or artist markers inside metadata`() {
        val managerClass = BoundaryId3Manager::class.java.name
        val songClass = BoundaryId3SongInfo::class.java.name
        val targets = listOf(
            OfficialProviderMethodTarget(managerClass, "m0", emptyList(), "void", isStatic = false),
            OfficialProviderMethodTarget(managerClass, "B", emptyList(), managerClass, isStatic = true),
            OfficialProviderMethodTarget(managerClass, "O", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(managerClass, "G", emptyList(), songClass, isStatic = false),
            OfficialProviderMethodTarget(songClass, "r3", emptyList(), "java.lang.String", isStatic = false),
        )
        val resolver = QQMusicNextTrackResolver.create(javaClass.classLoader!!, targets)
        val snapshot = resolver.resolve()!!

        assertEquals("7007", snapshot.current.id)
        assertEquals("Track, artist=Guest", snapshot.current.title)
        assertEquals("A·B", snapshot.current.artist)
        assertEquals("8008", snapshot.next?.id)
        assertEquals("Song Two", snapshot.next?.title)
        assertEquals("A, artist=B", snapshot.next?.artist)
    }

    @Test
    fun `every query for all known profiles and unknown versions passes OfficialProviderDexMethodQueryValidator`() {
        val cases = listOf(
            Triple(QQMusicRuntimePlan.MOBILE_PACKAGE, "20.6.5.8", 7228L),
            Triple(QQMusicRuntimePlan.MOBILE_PACKAGE, "20.7.5.8", 7308L),
            Triple(QQMusicRuntimePlan.MOBILE_PACKAGE, "20.9.8.8", 7608L),
            Triple(QQMusicRuntimePlan.MOBILE_PACKAGE, "20.10.0.0", 7700L),
            Triple(QQMusicRuntimePlan.HD_PACKAGE, "6.12.0.5", 6_120_005L),
            Triple(QQMusicRuntimePlan.HD_PACKAGE, "6.13.0.0", 6_130_000L),
            Triple(QQMusicRuntimePlan.MIUI_PACKAGE, "4.44.0.9", 4_440_009L),
            Triple(QQMusicRuntimePlan.MIUI_PACKAGE, "4.45.0.0", 4_450_000L),
        )
        cases.forEach { (packageName, versionName, versionCode) ->
            val queries = QQMusicNextTrackResolver.queries(packageName, versionName, versionCode)!!
            assertTrue(queries.isNotEmpty())
            assertEquals(queries.size, queries.map { it.cacheKey }.distinct().size)
            queries.forEach { query ->
                OfficialProviderDexMethodQueryValidator.validate(query)
            }
        }
    }

    @Test
    fun `fallback artist merge handles middle-dot artists and missing ID3 safely`() {
        assertEquals(
            "泰勒·斯威夫特",
            QQMusicNextTrackResolver.mergeShortMessageAndId3Artist(
                shortMessageArtist = "泰勒·斯威夫特·1989",
                id3Album = "1989",
                id3Artist = "泰勒·斯威夫特",
            ),
        )
        assertEquals(
            "周杰伦",
            QQMusicNextTrackResolver.mergeShortMessageAndId3Artist(
                shortMessageArtist = "周杰伦·叶惠美",
                id3Album = "叶惠美",
                id3Artist = "未知歌手",
            ),
        )
        assertEquals(
            "泰勒·斯威夫特",
            QQMusicNextTrackResolver.mergeShortMessageAndId3Artist(
                shortMessageArtist = "泰勒·斯威夫特",
                id3Album = null,
                id3Artist = null,
            ),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `resolver rejects unexpected target count`() {
        val managerClass = FakePlayerManager::class.java.name
        QQMusicNextTrackResolver.create(
            javaClass.classLoader!!,
            listOf(
                OfficialProviderMethodTarget(managerClass, "B", emptyList(), managerClass, isStatic = true),
            ),
        )
    }

    private class FakeSongInfo(
        private val b: Long,
        private val titleValue: String,
        private val artistValue: String,
        private val albumValue: String,
    ) {
        fun I2(): Long = b

        fun r3(): String = titleValue

        fun g4(): String = artistValue

        fun b(): BasicSongPro = BasicSongPro(ID3(titleValue, albumValue, artistValue))

        fun shortMessage(): String =
            "type = 0 id = $b name = $titleValue singer = $artistValue·$albumValue tmpPlayKey = key"
    }

    private class FakePlayerManager {
        fun m0() = Unit

        fun O(): FakeSongInfo = FakeSongInfo(1001L, "七里香", "周杰伦", "叶惠美")

        fun G(): FakeSongInfo = FakeSongInfo(2002L, "Blank Space", "泰勒·斯威夫特", "1989")

        companion object {
            @JvmStatic
            fun B(): FakePlayerManager = FakePlayerManager()
        }
    }

    private class MinimalSongInfo(
        private val idText: String,
        private val titleValue: String,
        private val singerText: String,
    ) {
        fun r3(): String = titleValue

        fun shortMessage(): String =
            "type = 0 id = $idText name = $titleValue singer = $singerText tmpPlayKey = key"
    }

    private class LegacyFallbackManager {
        fun m0() = Unit

        fun O(): MinimalSongInfo = MinimalSongInfo("3003", "稻香", "周杰伦")

        fun G(): MinimalSongInfo = MinimalSongInfo("4004", "Love Story", "泰勒·斯威夫特")

        companion object {
            @JvmStatic
            fun B(): LegacyFallbackManager = LegacyFallbackManager()
        }
    }

    private class DriftedIdSongInfo(
        private val b: Long,
        private val titleValue: String,
        private val artistValue: String,
        private val albumValue: String,
        private val rawShortMessage: String?,
    ) {
        fun r3(): String = titleValue

        fun b(): BasicSongPro = BasicSongPro(ID3(titleValue, albumValue, artistValue))

        fun shortMessage(): String? = rawShortMessage
    }

    private class DriftedIdManager {
        fun m0() = Unit

        fun O(): DriftedIdSongInfo = DriftedIdSongInfo(
            b = 9999L,
            titleValue = "晴天",
            artistValue = "周杰伦",
            albumValue = "叶惠美",
            rawShortMessage = "type = 0 id = 5005 name = 晴天 singer = 周杰伦·叶惠美 tmpPlayKey = key",
        )

        fun G(): DriftedIdSongInfo = DriftedIdSongInfo(
            b = 6006L,
            titleValue = "夜曲",
            artistValue = "周杰伦",
            albumValue = "十一月的萧邦",
            rawShortMessage = null,
        )

        companion object {
            @JvmStatic
            fun B(): DriftedIdManager = DriftedIdManager()
        }
    }

    private class BoundaryId3SongInfo(
        private val b: Long,
        private val titleValue: String,
        private val artistValue: String,
        private val albumValue: String,
    ) {
        fun r3(): String = titleValue

        fun b(): BasicSongPro = BasicSongPro(ID3(titleValue, albumValue, artistValue))

        fun shortMessage(): String =
            "type = 0 id = $b name = $titleValue singer = $artistValue·$albumValue tmpPlayKey = key"
    }

    private class BoundaryId3Manager {
        fun m0() = Unit

        fun O(): BoundaryId3SongInfo = BoundaryId3SongInfo(
            b = 7007L,
            titleValue = "Track, artist=Guest",
            artistValue = "A·B",
            albumValue = "Vol. 1, album=Deluxe",
        )

        fun G(): BoundaryId3SongInfo = BoundaryId3SongInfo(
            b = 8008L,
            titleValue = "Song Two",
            artistValue = "A, artist=B",
            albumValue = "Main Album",
        )

        companion object {
            @JvmStatic
            fun B(): BoundaryId3Manager = BoundaryId3Manager()
        }
    }
}
