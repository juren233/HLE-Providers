/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

import com.juren233.hle.providers.applemusic.xposed.parser.AppleLyricsParserAccess
import com.juren233.hyperlyricsenhanced.common.lyric.AppleNativeCompanionCodec
import com.juren233.hyperlyricsenhanced.common.lyric.AppleNativeCompanionLine
import com.juren233.hyperlyricsenhanced.common.lyric.LyricMetadataKeys
import com.juren233.hyperlyricsenhanced.lyric.model.RichLyricLine
import com.juren233.hyperlyricsenhanced.lyric.model.lyricMetadataOf
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.RemotePlayer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * 繁体中文系统 + 「逐行转逐字」目录源接管（issue 83，Everything Goes On，id=1833384255）：
 * Apple 原生对象带简体译文（逐行），目录源补充对象逐字但不带译文。两个对象都经
 * [PlaybackManager.onLyricsBuilt] 以 source=apple 发布，后到的补充对象决定核心里
 * 「Apple Music 原生」翻译有没有内容。
 */
class AppleCatalogTakeoverNativeTranslationTest {
    private val songId = "1833384255"
    private val published = mutableListOf<Song?>()
    private val savedFields = mutableMapOf<String, Any?>()
    private val savedDiskDirs = mutableMapOf<String, Any?>()
    private lateinit var diskDir: File

    private val access = AppleLyricsParserAccess.from(
        AppleMusicHookResolver(
            version = AppleMusicVersion("6.5.1", 1583L),
            classLookup = { name ->
                if (name == "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel") {
                    FakePlayerLyricsViewModel::class.java
                } else {
                    throw ClassNotFoundException(name)
                }
            },
        )
    )

    // 日志里两条对象的前几行：时间轴相同，目录源第 4 行文本与 Apple 略有差异（22 vs 21 字）。
    private val appleLines = listOf(
        Triple(15790, 21910, "Wake up, the sun's coming up and everything's fine"),
        Triple(21910, 27130, "Even when it hurts, you know it's gonna be alright"),
        Triple(27130, 32650, "Don't you worry about a thing"),
        Triple(32650, 36000, "Everything goes on, on"),
    )
    private val catalogTexts = listOf(
        "Wake up, the sun's coming up and everything's fine",
        "Even when it hurts, you know it's gonna be alright",
        "Don't you worry about a thing",
        "Everything goes on, on.",
    )
    private val simplifiedTranslations = listOf("醒来吧，太阳升起，一切安好", "即使受伤，你也知道会没事", "什么都不用担心", "一切都在继续")

    @Before
    fun setUp() {
        listOf(
            "player", "lyricsParserAccess", "hasKnownNativeLyrics", "isSupplementRevoked",
            "currentSongId", "lastSong", "lastPublishedSong", "lastPublishedDisplayTranslation",
            "lastNativeTranslatedSong",
        ).forEach { savedFields[it] = field(it).get(null) }
        setField("player", RecordingPlayer(published))
        setField("lyricsParserAccess", access)
        setField("hasKnownNativeLyrics", { id: String -> id == songId })
        setField("isSupplementRevoked", { _: String -> false })
        setField("currentSongId", songId)
        setField("lastSong", null)
        setField("lastPublishedSong", null)
        setField("lastPublishedDisplayTranslation", false)
        setField("lastNativeTranslatedSong", null)
        AppleNativeLyricsParseCache.resetForTest()
        diskDir = Files.createTempDirectory("catalog-takeover").toFile()
        diskDirFields.forEach { name ->
            val field = runCatching { diskField(name) }.getOrNull() ?: return@forEach
            savedDiskDirs[name] = field.get(DiskSongManager)
            field.set(DiskSongManager, File(diskDir, name))
        }
        DiskSongManager.delete(songId)
    }

    @After
    fun tearDown() {
        savedFields.forEach { (name, value) -> setField(name, value) }
        AppleNativeLyricsParseCache.resetForTest()
        DiskSongManager.delete(songId)
        savedDiskDirs.forEach { (name, value) -> diskField(name).set(DiskSongManager, value) }
        diskDir.deleteRecursively()
    }

    @Test
    fun `cached supplement restored on track change carries the Apple native translation of that song`() {
        // 原生对象（带简体译文）→ 目录源逐字补充对象：歌曲缓存只剩最后一次解析，即不带译文的补充歌词。
        publishNativeThenSupplement(catalogSupplementSong())
        DiskSongManager.saveMissingLyrics(missingLyricsRecord())
        // 切到别的歌再切回来；进程内记下的原生译文也不在了（例如 Apple Music 被系统回收后重启）。
        PlaybackManager.onSongChanged("6814997402")
        setField("lastNativeTranslatedSong", null)
        published.clear()

        PlaybackManager.onSongChanged(songId)

        val restored = published.first()!!
        assertEquals("先发出的是缓存里的补充歌词", catalogTexts, restored.lyrics.orEmpty().map { it.text })
        assertTrue(
            restored.metadata?.getString(LyricMetadataKeys.APPLE_MISSING_LYRICS_SUPPLEMENT).toBoolean(),
        )
        val companion = AppleNativeCompanionCodec.decode(
            restored.metadata?.getString(LyricMetadataKeys.APPLE_NATIVE_COMPANION),
        )
        assertEquals(appleLines.map { it.third }, companion?.map { it.text })
        assertEquals(appleLines.map { it.first.toLong() }, companion?.map { it.begin })
        assertEquals(simplifiedTranslations, companion?.map { it.translation })
    }

    @Test
    fun `cached supplement of a song without Apple native translation carries nothing extra`() {
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = FakeSong(songId, appleLines.map { (begin, end, text) -> FakeLine(begin, end, text, null, emptyList()) }),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )
        DiskSongManager.saveMissingLyrics(missingLyricsRecord())
        PlaybackManager.onSongChanged("6814997402")
        published.clear()

        PlaybackManager.onSongChanged(songId)

        assertNull(published.first()!!.metadata?.getString(LyricMetadataKeys.APPLE_NATIVE_COMPANION))
    }

    @Test
    fun `Apple native object rebuilt without translation keeps the last translated lines for the supplement`() {
        publishNativeThenSupplement(catalogSupplementSong())
        // Apple 同曲重建出不带译文的原生对象（例如译文还没下载完）：不能把记下的译文清掉。
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = FakeSong(songId, appleLines.map { (begin, end, text) -> FakeLine(begin, end, text, null, emptyList()) }),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )
        DiskSongManager.saveMissingLyrics(missingLyricsRecord())
        PlaybackManager.onSongChanged("6814997402")
        setField("lastNativeTranslatedSong", null)
        published.clear()

        PlaybackManager.onSongChanged(songId)

        val companion = AppleNativeCompanionCodec.decode(
            published.first()!!.metadata?.getString(LyricMetadataKeys.APPLE_NATIVE_COMPANION),
        )
        assertEquals(simplifiedTranslations, companion?.map { it.translation })
    }

    @Test
    fun `companion encoding round trips lines and skips songs without translation or pronunciation`() {
        val lines = listOf(
            AppleNativeCompanionLine(begin = 1L, text = "a", translation = "甲"),
            AppleNativeCompanionLine(begin = 2L, text = "b", roma = "bi"),
            AppleNativeCompanionLine(begin = 3L, text = ""),
        )
        assertEquals(lines, AppleNativeCompanionCodec.decode(AppleNativeCompanionCodec.encode(lines)))
        assertNull(AppleNativeCompanionCodec.encode(listOf(AppleNativeCompanionLine(begin = 1L, text = "a"))))
        assertNull(AppleNativeCompanionCodec.decode("not json"))
        assertNull(AppleNativeCompanionCodec.decode("""[{"b":1,"t":"a"}]"""))
    }

    @Test
    fun `catalog takeover keeps Apple native simplified translation as the published native translation`() {
        // 12:01:04.690 原生对象：逐行，带 zh-Hans 译文 → translatedLines=41
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = appleNativeSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        // 12:01:04.704 目录源补充对象（呈现 Hook）：逐字，不带译文 → translatedLines=0
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )

        val last = published.last()!!
        val lines = last.lyrics.orEmpty()
        // 发布的仍是目录源的逐字歌词
        assertEquals(catalogTexts, lines.map { it.text })
        assertTrue(lines.all { !it.words.isNullOrEmpty() })
        // 核心按这份歌词计算「Apple Music 原生」翻译：每行都要带 Apple 的简体译文
        assertEquals(simplifiedTranslations, lines.map { it.translation })
    }

    @Test
    fun `catalog supplement published before Apple native object gets the translation once native arrives`() {
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = appleNativeSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )

        assertEquals(simplifiedTranslations, published.last()!!.lyrics.orEmpty().map { it.translation })
    }

    @Test
    fun `catalog supplement of another song does not borrow translation`() {
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = appleNativeSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        val otherId = "6814997402"
        setField("currentSongId", otherId)
        setField("hasKnownNativeLyrics", { id: String -> id == otherId })
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(adamId = otherId),
            source = "apple",
            visibleSongId = otherId,
            playbackSongId = otherId,
            trigger = "presentation",
            supplementPointer = true,
        )

        assertTrue(published.last()!!.lyrics.orEmpty().all { it.translation.isNullOrBlank() })
    }

    @Test
    fun `lines that do not line up with Apple native lines stay without translation`() {
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = appleNativeSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        val shifted = appleLines.mapIndexed { index, (begin, end, _) ->
            Triple(begin + 60_000, end + 60_000, "unrelated line $index")
        }
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = FakeSong(songId, shifted.map { (begin, end, text) -> wordLine(begin, end, text) }),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )

        assertTrue(published.last()!!.lyrics.orEmpty().all { it.translation.isNullOrBlank() })
    }

    @Test
    fun `system language does not change the chain for simplified and traditional chinese`() {
        val original = Locale.getDefault()
        try {
            listOf("zh-Hans", "zh-Hans-CN", "zh-Hant", "zh-Hant-TW", "zh-Hant-HK").forEach { tag ->
                Locale.setDefault(Locale.forLanguageTag(tag))
                published.clear()
                setField("lastNativeTranslatedSong", null)
                AppleNativeLyricsParseCache.resetForTest()
                publishNativeThenSupplement(catalogSupplementSong())
                assertEquals(tag, simplifiedTranslations, published.last()!!.lyrics.orEmpty().map { it.translation })
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun `catalog supplement without any Apple native object stays without translation`() {
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = catalogSupplementSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )

        val lines = published.last()!!.lyrics.orEmpty()
        assertEquals(catalogTexts, lines.map { it.text })
        assertTrue(lines.all { it.translation.isNullOrBlank() })
    }

    @Test
    fun `manual third party lyrics with the same lines get Apple native translation`() {
        // 手动换成三方来源：正文写法不同（大小写、标点），行数与时间轴与原生一致。
        val thirdPartyTexts = listOf(
            "wake up the sun is coming up and everything is fine",
            "even when it hurts you know its gonna be alright",
            "dont you worry about a thing",
            "everything goes on",
        )
        publishNativeThenSupplement(
            FakeSong(
                songId,
                appleLines.mapIndexed { index, (begin, end, _) -> wordLine(begin + 120, end, thirdPartyTexts[index]) },
            )
        )

        val lines = published.last()!!.lyrics.orEmpty()
        assertEquals(thirdPartyTexts, lines.map { it.text })
        assertEquals(simplifiedTranslations, lines.map { it.translation })
    }

    @Test
    fun `supplement lyrics that carry their own translation keep it`() {
        val ownTranslations = listOf("三方译文一", "三方译文二", "三方译文三", "三方译文四")
        publishNativeThenSupplement(
            FakeSong(
                songId,
                appleLines.mapIndexed { index, (begin, end, _) ->
                    val line = wordLine(begin, end, catalogTexts[index])
                    FakeLine(begin, end, catalogTexts[index], ownTranslations[index], line.wordList)
                },
            )
        )

        assertEquals(ownTranslations, published.last()!!.lyrics.orEmpty().map { it.translation })
    }

    @Test
    fun `third party lyrics split differently only take translation where text and time match`() {
        // 三方把第 1 行拆成两行，共 5 行：只有正文相同且时间相近的行能接上译文。
        val split = listOf(
            Triple(15790, 18800, "Wake up, the sun's coming up"),
            Triple(18800, 21910, "and everything's fine"),
            Triple(21910, 27130, "Even when it hurts, you know it's gonna be alright"),
            Triple(27130, 32650, "Don't you worry about a thing"),
            Triple(32650, 36000, "Everything goes on, on"),
        )
        publishNativeThenSupplement(FakeSong(songId, split.map { (begin, end, text) -> wordLine(begin, end, text) }))

        assertEquals(
            listOf(null, null, simplifiedTranslations[1], simplifiedTranslations[2], simplifiedTranslations[3]),
            published.last()!!.lyrics.orEmpty().map { it.translation },
        )
    }

    private fun publishNativeThenSupplement(supplement: FakeSong) {
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = appleNativeSong(),
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "build",
        )
        PlaybackManager.onLyricsBuilt(
            nativeSongObj = supplement,
            source = "apple",
            visibleSongId = songId,
            playbackSongId = songId,
            trigger = "presentation",
            supplementPointer = true,
        )
    }

    private fun appleNativeSong() = FakeSong(
        songId,
        appleLines.mapIndexed { index, (begin, end, text) ->
            FakeLine(begin, end, text, simplifiedTranslations[index], emptyList())
        },
    )

    private fun catalogSupplementSong(adamId: String = songId) = FakeSong(
        adamId,
        appleLines.mapIndexed { index, (begin, end, _) -> wordLine(begin, end, catalogTexts[index]) },
    )

    private fun wordLine(begin: Int, end: Int, text: String): FakeLine {
        val tokens = text.split(" ")
        val step = (end - begin) / tokens.size
        val words = tokens.mapIndexed { index, token ->
            FakeWord(if (index < tokens.lastIndex) "$token " else token, begin + index * step, begin + (index + 1) * step)
        }
        return FakeLine(begin, end, text, null, words)
    }

    /** 与无歌词补充保存的记录相同：本曲已确认用三方来源，切回来时按补充歌词发布缓存。 */
    private fun missingLyricsRecord() = com.juren233.hyperlyricsenhanced.lyric.model.Song(
        id = songId,
        name = "Everything Goes On",
        metadata = lyricMetadataOf(
            LyricMetadataKeys.APPLE_MISSING_LYRICS_SUPPLEMENT to "true",
            LyricMetadataKeys.APPLE_MISSING_LYRICS_SOURCE to "NE",
        ),
        lyrics = catalogTexts.mapIndexed { index, text ->
            RichLyricLine(begin = appleLines[index].first.toLong(), end = appleLines[index].second.toLong(), text = text)
        },
    )

    private val diskDirFields = listOf("baseDir", "missingLyricsBaseDir", "appleNativeCompanionBaseDir")

    private fun diskField(name: String) =
        DiskSongManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun field(name: String) =
        PlaybackManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun setField(name: String, value: Any?) = field(name).set(null, value)

    private class RecordingPlayer(private val sink: MutableList<Song?>) : RemotePlayer {
        override val isActive: Boolean get() = true
        override fun setSong(song: Song?): Boolean { sink += song; return true }
        override fun setPlaybackState(playing: Boolean) = true
        override fun seekTo(position: Long) = true
        override fun setPosition(position: Long) = true
        override fun setPositionUpdateInterval(interval: Int) = true
        override fun sendText(text: String?) = true
        override fun setDisplayTranslation(isDisplayTranslation: Boolean) = true
        override fun setDisplayRoma(isDisplayRoma: Boolean) = true
        override fun setPlaybackState(state: android.media.session.PlaybackState?) = true
    }

    private class FakePlayerLyricsViewModel {
        @Suppress("UNUSED_PARAMETER")
        fun loadLyrics(song: Any) = Unit
    }

    private class FakeSong(private val adamId: String, lines: List<FakeLine>) {
        private val sections = FakePointerVector(listOf(FakePointer(FakeSection(FakePointerVector(lines.map(::FakePointer))))))
        fun getAdamId(): String = adamId
        fun getAgents(): FakePointerVector = FakePointerVector(emptyList())
        fun getDuration(): Int = 202000
        fun getSections(): FakePointerVector = sections
    }

    private class FakeSection(private val lines: FakePointerVector) {
        fun getAgent(): String = ""
        fun getBegin(): Int = 0
        fun getEnd(): Int = 202000
        fun getDuration(): Int = 202000
        fun getLines(): FakePointerVector = lines
    }

    private class FakeLine(
        private val begin: Int,
        private val end: Int,
        private val text: String,
        private val translation: String?,
        val wordList: List<FakeWord>,
    ) {
        private val wordVector = FakePointerVector(wordList.map(::FakePointer))
        fun getAgent(): String = ""
        fun getBegin(): Int = begin
        fun getEnd(): Int = end
        fun getDuration(): Int = end - begin
        fun getHtmlLineText(): String = text
        fun getWords(): FakePointerVector = wordVector
        fun getHtmlTranslationLineText(): String? = translation
        fun getBackgroundWords(includeEmpty: Boolean): FakePointerVector = FakePointerVector(emptyList())
        fun getHtmlBackgroundVocalsLineText(): String? = null
        fun getHtmlTranslatedBackgroundVocalsLineText(): String? = null
        fun getHtmlPronunciationLineText(): String? = null
        fun getHtmlPronunciationBackgroundVocalsLineText(): String? = null
    }

    private class FakeWord(private val text: String, private val begin: Int, private val end: Int) {
        fun getAgent(): String = ""
        fun getBegin(): Int = begin
        fun getEnd(): Int = end
        fun getDuration(): Int = end - begin
        fun getHtmlLineText(): String = text
    }

    private class FakePointer(private val value: Any) {
        fun get(): Any = value
    }

    private class FakePointerVector(private val values: List<FakePointer>) {
        fun size(): Long = values.size.toLong()
        fun get(index: Long): FakePointer = values[index.toInt()]
    }
}
