/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.qqmusic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QQMusicLyricTrackCoordinatorTest {
    @Test
    fun `HD replaces queue local MediaSession ID with verified SongInfo ID`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)

        assertTrue(
            coordinator.onMetadata(
                track("4137", "Spotlight (聚光灯)", "蔡徐坤"),
            ) is QQMusicLyricTrackDecision.AwaitingVerifiedId,
        )

        val decision = coordinator.onQueueSnapshot(
            snapshot("451887939", "Spotlight（聚光灯）", "蔡徐坤"),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("451887939", decision.track.id)
        assertEquals("Spotlight (聚光灯)", decision.track.title)
        assertEquals(202_000L, decision.track.duration)
        // 快照数字 ID 已被应用内数据验证，换算器可直接透传
        assertTrue(decision.track.idTrusted)
    }

    @Test
    fun `HD refuses stale SongInfo identity while tracks are crossing`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)

        coordinator.onQueueSnapshot(snapshot("100", "Song A", "Artist A"))
        val first = coordinator.onMetadata(track("4081", "Song B", "Artist B"))

        assertTrue(first is QQMusicLyricTrackDecision.AwaitingVerifiedId)

        val second = coordinator.onQueueSnapshot(snapshot("200", "Song B", "Artist B"))
            as QQMusicLyricTrackDecision.Load
        assertEquals("200", second.track.id)
    }

    @Test
    fun `HD loads current SongInfo when queue changes before metadata callback`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)

        coordinator.onMetadata(track("4073", "Song A", "Artist A"))
        assertTrue(
            coordinator.onQueueSnapshot(
                snapshot("100", "Song A", "Artist A"),
            ) is QQMusicLyricTrackDecision.Load,
        )

        val next = coordinator.onQueueSnapshot(
            snapshot("200", "Song B", "Artist B"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("200", next.track.id)
        assertEquals("Song B", next.track.title)
        assertEquals(0L, next.track.duration)
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("200", "Song B", "Artist B")),
        )
    }

    @Test
    fun `HD can load current SongInfo before any media metadata callback`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)

        val decision = coordinator.onQueueSnapshot(
            snapshot("261863461", "Dreamland", "Glass Animals"),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("261863461", decision.track.id)
        assertEquals("Dreamland", decision.track.title)
        assertEquals("Glass Animals", decision.track.artist)
    }

    @Test
    fun `HD rejects invalid current SongInfo instead of requesting unrelated lyrics`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("0", "Dreamland", "Glass Animals")),
        )
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("261863461", "Dreamland", "")),
        )
    }

    @Test
    fun `repeated HD snapshot does not trigger another lyric download`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)
        val snapshot = snapshot("451887939", "Spotlight (聚光灯)", "蔡徐坤")

        coordinator.onMetadata(track("4137", "Spotlight (聚光灯)", "蔡徐坤"))
        assertTrue(coordinator.onQueueSnapshot(snapshot) is QQMusicLyricTrackDecision.Load)
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot),
        )
    }

    @Test
    fun `changing HD queue local MediaSession ID does not reload the same song`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.HD_PACKAGE)
        val first = coordinator.onQueueSnapshot(
            snapshot("451887939", "Spotlight (聚光灯)", "蔡徐坤"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("451887939", first.track.id)

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onMetadata(track("4137", "Spotlight (聚光灯)", "蔡徐坤")),
        )

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onMetadata(
                track("4209", "Spotlight (聚光灯)", "蔡徐坤"),
            ),
        )
    }

    @Test
    fun `mobile keeps using MediaSession song ID`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MOBILE_PACKAGE)

        val decision = coordinator.onMetadata(
            track("368304013", "Hug me", "蔡徐坤"),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("368304013", decision.track.id)
        // 手机版 MEDIA_ID 原值未经应用内数据验证，换算器必须搜索校验（issue #62）
        assertFalse(decision.track.idTrusted)
    }

    // ---- 手机版 App 关联 ID（2026-11-09：主进程快照经广播转给播放进程）----

    @Test
    fun `mobile attaches snapshot IDs even when snapshot artist is empty`() {
        // 2026-11-09 真机调试日志：QQ 20.9.5.8 快照歌手为空串，ID 正确（Hello 105345627）
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MOBILE_PACKAGE)

        coordinator.onMetadata(track("46", "Hello", "Adele"))
        val decision = coordinator.onQueueSnapshot(
            QQMusicQueueSnapshot(
                current = QQMusicTrackSnapshot("105345627", "Hello", ""),
                next = QQMusicTrackSnapshot("509884965", "勿听", ""),
            ),
        ) as QQMusicLyricTrackDecision.Load

        // 会话 ID 仍是本地库编号；候选只附带，按当前曲、下一首的顺序由换算器逐个核对
        assertEquals("46", decision.track.id)
        assertEquals(listOf("105345627", "509884965"), decision.track.appLinkedSongIds)
        assertFalse(decision.track.idTrusted)
    }

    @Test
    fun `mobile keeps lagging snapshot candidates for the resolver to verify`() {
        // 切歌瞬间快照还停在上一首：新歌是「下一首」，不按快照歌名预筛
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MOBILE_PACKAGE)

        coordinator.onQueueSnapshot(
            QQMusicQueueSnapshot(
                current = QQMusicTrackSnapshot("379779882", "Paris", ""),
                next = QQMusicTrackSnapshot("378883308", "Lavender Haze (Explicit)", ""),
            ),
        )
        val decision = coordinator.onMetadata(track("29", "Lavender Haze (Explicit)", "Taylor Swift"))
            as QQMusicLyricTrackDecision.Load

        assertEquals("29", decision.track.id)
        assertEquals(listOf("379779882", "378883308"), decision.track.appLinkedSongIds)
    }

    @Test
    fun `mobile drops invalid and duplicate snapshot IDs`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MOBILE_PACKAGE)

        coordinator.onQueueSnapshot(
            QQMusicQueueSnapshot(
                current = QQMusicTrackSnapshot("0", "Hello", ""),
                next = QQMusicTrackSnapshot("-1", "勿听", ""),
            ),
        )
        val invalid = coordinator.onMetadata(track("46", "Hello", "Adele"))
            as QQMusicLyricTrackDecision.Load
        assertTrue(invalid.track.appLinkedSongIds.isEmpty())

        val duplicate = coordinator.onQueueSnapshot(
            QQMusicQueueSnapshot(
                current = QQMusicTrackSnapshot("105345627", "Hello", ""),
                next = QQMusicTrackSnapshot("105345627", "Hello", ""),
            ),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals(listOf("105345627"), duplicate.track.appLinkedSongIds)
    }

    @Test
    fun `repeated mobile snapshot with same candidates does not reload`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MOBILE_PACKAGE)
        val snap = snapshot("105345627", "Hello", "")

        coordinator.onMetadata(track("46", "Hello", "Adele"))
        assertTrue(coordinator.onQueueSnapshot(snap) is QQMusicLyricTrackDecision.Load)
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snap),
        )
    }

    @Test
    fun `mobile publication identity ignores app linked IDs`() {
        // 发布身份只看歌名/歌手：同一首歌先按歌名匹配、后收到候选时走「升级替换」，
        // 不先清屏（QQMusicPluginEntry.load 的 upgrade 分支）
        val plain = track("46", "Hello", "Adele")
        val linked = plain.copy(appLinkedSongIds = listOf("105345627"))
        assertEquals(
            plain.publishedIdentityKey(QQMusicRuntimePlan.MOBILE_PACKAGE),
            linked.publishedIdentityKey(QQMusicRuntimePlan.MOBILE_PACKAGE),
        )
    }

    @Test
    fun `MIUI replaces songmid with matching SongInfo numeric ID`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        coordinator.onMetadata(track("003iXtVK2B6Zk6", "this is what winter feels like", "JVKE"))
        val decision = coordinator.onQueueSnapshot(
            snapshot("463324123", "this is what winter feels like", "JVKE"),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("463324123", decision.track.id)
        assertEquals("this is what winter feels like", decision.track.title)
        assertEquals("JVKE", decision.track.artist)
        assertEquals(202_000L, decision.track.duration)
        assertTrue(decision.track.idTrusted)
    }

    @Test
    fun `MIUI strips SDK flag bits from SongInfo id`() {
        // 4.44.0.9 真机实测：SongInfomation.getId() = songId | 0x2000000000000000
        // （陈粒《虚拟》107762076 → 2305843009321456028），带标志位请求歌词返回空内容
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        coordinator.onMetadata(track("0019lfLV2Rl8VH", "虚拟", "陈粒"))
        val decision = coordinator.onQueueSnapshot(
            snapshot("2305843009321456028", "虚拟", "陈粒"),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("107762076", decision.track.id)
    }

    @Test
    fun `MIUI trusts snapshot identity even when it lags behind metadata`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        // 切歌瞬间快照仍是另一首：无条件信任快照（SystemUI 校验拒绝误显示，
        // 下一轮轮询自愈），发布快照的数字 ID 与权威真名
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(
                snapshot("319782348", "A Different Song", "Glass Animals"),
            ),
        )
        val decision = coordinator.onMetadata(
            track("002sXsnt1doEOH", "The Other Side of Paradise（天堂彼岸）", "Glass Animals"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("319782348", decision.track.id)
        assertEquals("A Different Song", decision.track.title)
    }

    @Test
    fun `MIUI ignores invalid SongInfo id and keeps songmid`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("0", "this is what winter feels like", "JVKE")),
        )
        val decision = coordinator.onMetadata(
            track("003iXtVK2B6Zk6", "this is what winter feels like", "JVKE"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("003iXtVK2B6Zk6", decision.track.id)
        // 无快照可用：数字/歌曲 ID 均未获应用内验证，songmid 兜底换算自带标题校验
        assertFalse(decision.track.idTrusted)
    }

    @Test
    fun `MIUI snapshot without metadata waits for media callback`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("463324123", "this is what winter feels like", "JVKE")),
        )

        // 元数据回调到达后，与已缓存的快照同曲：直接用数字 ID
        val decision = coordinator.onMetadata(
            track("003iXtVK2B6Zk6", "this is what winter feels like", "JVKE"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("463324123", decision.track.id)
    }

    @Test
    fun `repeated MIUI snapshot does not trigger another lyric download`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        coordinator.onMetadata(track("003iXtVK2B6Zk6", "this is what winter feels like", "JVKE"))
        assertTrue(
            coordinator.onQueueSnapshot(
                snapshot("463324123", "this is what winter feels like", "JVKE"),
            ) is QQMusicLyricTrackDecision.Load,
        )
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("463324123", "this is what winter feels like", "JVKE")),
        )
    }

    @Test
    fun `free edition waits for OpenAPI snapshot then loads its identity`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)

        // 会话没有 MEDIA_ID：先发占位，不按会话标题取词
        val first = coordinator.onMetadata(freeMetadata("晴天", "周杰伦", 269_000L))
        assertTrue(first is QQMusicLyricTrackDecision.AwaitingVerifiedId)

        val load = coordinator.onQueueSnapshot(snapshot("97773", "晴天", "周杰伦"))
            as QQMusicLyricTrackDecision.Load
        assertEquals("97773", load.track.id)
        assertEquals("晴天", load.track.title)
        assertEquals("周杰伦", load.track.artist)
        // 快照没给时长、会话与快照同曲：用会话时长
        assertEquals(269_000L, load.track.duration)
        assertNull(load.track.sessionMediaId)
        // 简洁版 ID 来源未经真机验证，交给换算器用详情接口核对
        assertFalse(load.track.idTrusted)
    }

    @Test
    fun `free edition ignores lyric lines written into session metadata`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        coordinator.onQueueSnapshot(snapshot("97773", "晴天", "周杰伦", duration = 269_000L))
        coordinator.onMetadata(freeMetadata("晴天", "周杰伦", 269_000L))

        // App 自带的状态栏/蓝牙歌词把标题改成歌词行、歌手改成「歌名-歌手」
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onMetadata(freeMetadata("故事的小黄花", "晴天-周杰伦", 0L)),
        )
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("97773", "晴天", "周杰伦", duration = 269_000L)),
        )
    }

    @Test
    fun `free edition follows snapshot to the next song`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        coordinator.onMetadata(freeMetadata("晴天", "周杰伦", 269_000L))
        coordinator.onQueueSnapshot(snapshot("97773", "晴天", "周杰伦"))

        // 快照先切到下一首、会话还停在上一首：按快照取词，时长不能借上一首的
        val next = coordinator.onQueueSnapshot(snapshot("102065756", "稻香", "周杰伦"))
            as QQMusicLyricTrackDecision.Load
        assertEquals("102065756", next.track.id)
        assertEquals("稻香", next.track.title)
        assertEquals(0L, next.track.duration)
    }

    @Test
    fun `free edition starts from snapshot when no session metadata arrived yet`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)

        val load = coordinator.onQueueSnapshot(
            snapshot("97773", "晴天", "周杰伦", duration = 269_000L),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("97773", load.track.id)
        assertEquals(269_000L, load.track.duration)
    }

    @Test
    fun `free edition does not load from unusable snapshot`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("0", "晴天", "周杰伦")),
        )
        assertTrue(
            coordinator.onMetadata(freeMetadata("晴天", "周杰伦", 269_000L))
                is QQMusicLyricTrackDecision.AwaitingVerifiedId,
        )
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("97773", "", "周杰伦")),
        )
    }

    @Test
    fun `free edition keeps the full session artist list when snapshot has only the first singer`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        coordinator.onMetadata(freeMetadata("武设姑娘", "喻志博/李雅戈", 192_641L))

        // getSingerName() 只给第一位歌手；SystemUI 按会话歌手核对身份，必须发会话写法
        val load = coordinator.onQueueSnapshot(
            snapshot("214981323", "武设姑娘", "喻志博", duration = 192_000L),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("喻志博/李雅戈", load.track.artist)

        // 会话随后被蓝牙歌词改写：沿用已确认的写法，不切回快照歌手重新发布
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onMetadata(freeMetadata("想拍成电影", "武设姑娘-喻志博/李雅戈", 0L)),
        )
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("214981323", "武设姑娘", "喻志博", duration = 192_000L)),
        )
    }

    @Test
    fun `free edition takes the full artist from the bluetooth lyrics artist field`() {
        // 2026-11-30 真机：简洁版开「蓝牙歌词」放 Unstable（Justin Bieber/The Kid LAROI），岛上只有歌名占位。
        // 简洁版有歌词行时写 TITLE=歌词行、ARTIST=「歌名-歌手」（HostMediaSession.d()/e()），
        // Unstable 第一句从 0 秒开始，插件从没见过会话标题等于歌名。快照 getSingerName() 只给第一位歌手，
        // 插件发「Justin Bieber」，SystemUI 从「歌名-歌手」拆出完整歌手核对身份，整首歌词被当成别的歌丢掉。
        val sessionFirst = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        sessionFirst.onMetadata(
            freeMetadata("Uh-uh unstable", "Unstable-Justin Bieber/The Kid LAROI", 158_000L),
        )
        val load = sessionFirst.onQueueSnapshot(
            snapshot("300113889", "Unstable", "Justin Bieber", duration = 158_000L),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("Unstable", load.track.title)
        assertEquals("Justin Bieber/The Kid LAROI", load.track.artist)

        // 快照先到：先按快照歌手发，会话一到就改用完整写法
        val snapshotFirst = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        snapshotFirst.onQueueSnapshot(snapshot("300113889", "Unstable", "Justin Bieber", duration = 158_000L))
        val reload = snapshotFirst.onMetadata(
            freeMetadata("Lyrics by：Josh Gudwin/Justin Bieber", "Unstable-Justin Bieber/The Kid LAROI", 158_000L),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("Justin Bieber/The Kid LAROI", reload.track.artist)
    }

    @Test
    fun `free edition ignores bluetooth lyrics artist field of another song`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        // 快照已切到下一首、会话还是上一首的「歌名-歌手」：歌名对不上，不借用
        coordinator.onMetadata(freeMetadata("故事的小黄花", "晴天-周杰伦/方文山", 269_000L))
        val load = coordinator.onQueueSnapshot(snapshot("102065756", "稻香", "周杰伦"))
            as QQMusicLyricTrackDecision.Load
        assertEquals("周杰伦", load.track.artist)
    }

    @Test
    fun `free edition ignores session artist of a different singer group`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.FREE_PACKAGE)
        coordinator.onMetadata(freeMetadata("晴天", "群星", 269_000L))

        val load = coordinator.onQueueSnapshot(snapshot("97773", "晴天", "周杰伦"))
            as QQMusicLyricTrackDecision.Load
        assertEquals("周杰伦", load.track.artist)
    }

    private fun freeMetadata(title: String, artist: String, duration: Long) =
        QQMusicLyricTrack(id = "", title = title, artist = artist, duration = duration)

    private fun track(id: String, title: String, artist: String, duration: Long = 202_000L) =
        QQMusicLyricTrack(
            id = id,
            title = title,
            artist = artist,
            duration = duration,
        )

    private fun snapshot(
        id: String,
        title: String,
        artist: String,
        songMid: String? = null,
        duration: Long = 0L,
    ) = QQMusicQueueSnapshot(
        current = QQMusicTrackSnapshot(id, title, artist, songMid, duration),
        next = null,
    )

    @Test
    fun `MIUI binds truncated title by containment and adopts full snapshot name`() {
        // 真机实测：App 元数据标题 golden hour，QQ 真名 In your golden hour
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        coordinator.onMetadata(track("002jsOVo03DMQG", "golden hour", "JVKE"))
        val decision = coordinator.onQueueSnapshot(
            snapshot("236084449", "In your golden hour", "JVKE"),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("236084449", decision.track.id)
        assertEquals("In your golden hour", decision.track.title)
        assertEquals("JVKE", decision.track.artist)
    }

    @Test
    fun `MIUI binds polluted title by duration and artist match`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        // 标题被车载歌词改写成歌词行、真名无法从元数据恢复：时长+歌手绑定
        coordinator.onMetadata(
            track("001N3vAw4KogM1", "看着我坠啊坠啊坠落到云里", "陈粒", duration = 250_000L),
        )
        val decision = coordinator.onQueueSnapshot(
            snapshot("107762076", "虚拟", "陈粒", duration = 250_000L),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("107762076", decision.track.id)
        assertEquals("虚拟", decision.track.title)
    }

    @Test
    fun `MIUI adopts snapshot even when metadata identity is fully unrelated`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        // 歌手/时长/标题全不同也采用快照（播放器当前曲即权威），元数据仅作兜底
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(
                snapshot("107762076", "虚拟", "陈粒", duration = 250_000L),
            ),
        )
        val decision = coordinator.onMetadata(
            track("0039MnYb0qxYhV", "晴天", "周杰伦", duration = 269_000L),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("107762076", decision.track.id)
        assertEquals("虚拟", decision.track.title)
    }

    @Test
    fun `MIUI binds by songmid and adopts authoritative identity under pollution`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        // 冷启动落到歌曲中段：元数据标题是首采样歌词行，策略无法恢复真名
        coordinator.onMetadata(track("001AzzRc42NBVo", "看着我坠啊坠啊坠落到云里", "陈粒"))
        val decision = coordinator.onQueueSnapshot(
            // SongInfomation.getId() = songId | 0x2000000000000000（438910555 → 带标志位）
            snapshot(
                "2305843009652604507",
                "唯一",
                "陈粒",
                songMid = "001AzzRc42NBVo",
            ),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("438910555", decision.track.id)
        assertEquals("唯一", decision.track.title)
        assertEquals("陈粒", decision.track.artist)
    }

    @Test
    fun `MIUI snapshot adoption does not depend on songmid field`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(
                snapshot(
                    "2305843009652604507",
                    "唯一",
                    "陈粒",
                    songMid = "001AzzRc42NBVo",
                ),
            ),
        )
        // songMid 字段运行时常为空，绑定不依赖它：元数据回调直接采用快照数字 ID
        val decision = coordinator.onMetadata(
            track("0039MnYb0qxYhV", "晴天", "周杰伦"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("438910555", decision.track.id)
        assertEquals("唯一", decision.track.title)
    }

    @Test
    fun `MIUI songmid binding tolerates polluted title but requires same song`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)

        // songmid 相等即绑定，即使元数据标题被污染成歌词行、歌手字段格式不同
        coordinator.onMetadata(track("001AzzRc42NBVo", "You cut me open", "Love Somebody-LAUV"))
        val decision = coordinator.onQueueSnapshot(
            snapshot(
                "2305843009652604507",
                "唯一",
                "陈粒",
                songMid = "001azzrc42nbvo",
            ),
        ) as QQMusicLyricTrackDecision.Load

        assertEquals("438910555", decision.track.id)
        assertEquals("唯一", decision.track.title)
    }

    @Test
    fun `MIUI queue first does not attach previous session ID and metadata rebinds lyrics`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)
        coordinator.onMetadata(
            track("old-session", "Beautiful Stranger", "Laufey")
                .copy(sessionMediaId = "old-session"),
        )

        val early = coordinator.onQueueSnapshot(
            snapshot("104883226", "再见", "G.E.M.邓紫棋"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("104883226", early.track.id)
        assertEquals(null, early.track.sessionMediaId)

        val rebound = coordinator.onMetadata(
            track("new-session", "再见", "G.E.M.邓紫棋")
                .copy(sessionMediaId = "new-session"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("104883226", rebound.track.id)
        assertEquals("new-session", rebound.track.sessionMediaId)
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onMetadata(
                track("new-session", "再见", "G.E.M.邓紫棋")
                    .copy(sessionMediaId = "new-session"),
            ),
        )
    }

    @Test
    fun `MIUI keeps session ID when snapshot has longer version of the same title`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)
        coordinator.onMetadata(
            track("session-1", "golden hour", "JVKE")
                .copy(sessionMediaId = "session-1"),
        )
        val decision = coordinator.onQueueSnapshot(
            snapshot("236084449", "In your golden hour", "JVKE"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("session-1", decision.track.sessionMediaId)
    }

    @Test
    fun `MIUI metadata switching before the snapshot waits instead of reloading the previous song`() {
        // 2026-11-09 真机（小米音乐 4.48.0.1）：新歌元数据先到、快照约 1 s 后才更新，
        // 原先会按快照里的上一首重新下载并发布
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)
        coordinator.onMetadata(
            track("0019GXTz1OM6Wu", "半岛铁盒", "周杰伦").copy(sessionMediaId = "0019GXTz1OM6Wu"),
        )
        val previous = coordinator.onQueueSnapshot(
            snapshot("2305843009213791713", "半岛铁盒", "周杰伦"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("0019GXTz1OM6Wu", previous.track.sessionMediaId)

        val next = track("003EjrkZ2y6gOo", "Getting Over You", "LAUV")
            .copy(sessionMediaId = "003EjrkZ2y6gOo")
        val waiting = coordinator.onMetadata(next) as QQMusicLyricTrackDecision.AwaitingVerifiedId
        assertEquals("Getting Over You", waiting.track.title)
        assertEquals("003EjrkZ2y6gOo", waiting.track.sessionMediaId)
        // 下一轮轮询快照仍未更新：不重复发占位
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onQueueSnapshot(snapshot("2305843009213791713", "半岛铁盒", "周杰伦")),
        )

        val loaded = coordinator.onQueueSnapshot(
            snapshot("2305843009427741615", "Getting Over You", "LAUV"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("214047663", loaded.track.id)
        assertEquals("003EjrkZ2y6gOo", loaded.track.sessionMediaId)
    }

    @Test
    fun `MIUI polluted metadata on the same session keeps using the confirmed snapshot`() {
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)
        coordinator.onMetadata(
            track("002OPrTT20AJLy", "House Tour", "Sabrina Carpenter")
                .copy(sessionMediaId = "002OPrTT20AJLy"),
        )
        coordinator.onQueueSnapshot(snapshot("2305843009813697348", "House Tour", "Sabrina Carpenter"))

        // 车载歌词把标题改成歌词行，会话 MEDIA_ID 没变：不是切歌，不进入等待
        val decision = coordinator.onMetadata(
            track("002OPrTT20AJLy", "Lyrics by：Jack Antonoff/John", "Sabrina Carpenter")
                .copy(sessionMediaId = "002OPrTT20AJLy"),
        )
        assertFalse(decision is QQMusicLyricTrackDecision.AwaitingVerifiedId)
    }

    @Test
    fun `MIUI unconfirmed snapshot is still adopted when metadata switches first`() {
        // 快照从未与元数据确认同曲（例如冷启动时元数据已被污染）：没有过期证据，照旧采用快照
        val coordinator = QQMusicLyricTrackCoordinator(QQMusicRuntimePlan.MIUI_PACKAGE)
        coordinator.onMetadata(
            track("001AzzRc42NBVo", "看着我坠啊坠啊坠落到云里", "陈粒").copy(sessionMediaId = "s1"),
        )
        val adopted = coordinator.onQueueSnapshot(
            snapshot("107762076", "虚拟", "陈粒"),
        ) as QQMusicLyricTrackDecision.Load
        assertEquals("107762076", adopted.track.id)

        // 与已发出的快照取词身份相同（未确认时会话 ID 本就不随附），不进入等待也不重复下载
        assertEquals(
            QQMusicLyricTrackDecision.Unchanged,
            coordinator.onMetadata(
                track("0039MnYb0qxYhV", "晴天", "周杰伦").copy(sessionMediaId = "s2"),
            ),
        )
    }

    @Test
    fun `MIUI publication identity changes with session while HD identity does not`() {
        val first = track("songmid", "再见", "G.E.M.邓紫棋")
            .copy(sessionMediaId = "old-session")
        val rebound = first.copy(id = "104883226", sessionMediaId = "new-session")
        assertTrue(
            first.publishedIdentityKey(QQMusicRuntimePlan.MIUI_PACKAGE) !=
                rebound.publishedIdentityKey(QQMusicRuntimePlan.MIUI_PACKAGE),
        )
        assertEquals(
            first.publishedIdentityKey(QQMusicRuntimePlan.HD_PACKAGE),
            rebound.publishedIdentityKey(QQMusicRuntimePlan.HD_PACKAGE),
        )
    }
}
