/*
 * Copyright 2026 juren233
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package com.juren233.hle.providers.applemusic.xposed

/**
 * 插件内菜单、弹窗与歌词海报文案的简转繁。
 *
 * 文案源头都是简体；繁体通用版只换字形，香港、台湾版先按各自用词替换词组，再换字形。
 * 字表只覆盖插件文案实际用到的字，新增文案时由单测检查是否漏字。
 */
internal object AppleTraditionalChineseText {
    fun convert(text: String, variant: AppleChineseVariant): String {
        val phrases = when (variant) {
            AppleChineseVariant.SIMPLIFIED -> return text
            AppleChineseVariant.TRADITIONAL -> emptyList()
            AppleChineseVariant.HONG_KONG -> HONG_KONG_PHRASES
            AppleChineseVariant.TAIWAN -> TAIWAN_PHRASES
        }
        var result = text
        phrases.forEach { (simplified, regional) -> result = result.replace(simplified, regional) }
        return buildString(result.length) {
            result.forEach { char -> append(CHARACTERS[char] ?: char) }
        }
    }

    /** 插件文案用到的简体字到繁体字。 */
    internal val CHARACTERS: Map<Char, Char> = mapOf(
        '乐' to '樂', '云' to '雲', '从' to '從', '余' to '餘', '册' to '冊',
        '击' to '擊', '动' to '動', '发' to '發', '听' to '聽', '启' to '啟',
        '图' to '圖', '将' to '將', '带' to '帶', '开' to '開', '当' to '當',
        '扫' to '掃', '择' to '擇', '换' to '換', '无' to '無', '显' to '顯',
        '暂' to '暫', '来' to '來', '检' to '檢', '点' to '點', '码' to '碼',
        '线' to '線', '缓' to '緩', '网' to '網', '获' to '獲', '补' to '補',
        '词' to '詞', '译' to '譯', '试' to '試', '败' to '敗', '选' to '選',
        '页' to '頁',
    )

    /** 港台共用的词组，接在各自地区词组后面替换。 */
    private val SHARED_REGIONAL_PHRASES: List<Pair<String, String>> = listOf(
        "上次检索暂无" to "上次搜尋沒有",
        "保存到相册" to "儲存至相簿",
        "保存图片" to "儲存圖片",
        "其余源" to "其餘來源",
        "当前使用" to "目前使用",
        "当前歌曲" to "目前歌曲的",
        "来源信息" to "來源資訊",
        "未找到" to "找不到",
        "检索" to "搜尋",
        "打开" to "開啟",
    )

    private val HONG_KONG_PHRASES: List<Pair<String, String>> = listOf(
        "点击重试" to "按一下重試",
        "重新获取" to "重新載入",
        "正在获取" to "正在載入",
        "获取中" to "載入中",
        "自带" to "內置",
        "在线" to "網上",
    ) + SHARED_REGIONAL_PHRASES

    private val TAIWAN_PHRASES: List<Pair<String, String>> = listOf(
        "点击重试" to "點一下重試",
        "重新获取" to "重新取得",
        "正在获取" to "正在取得",
        "获取中" to "載入中",
        "生成图片" to "產生圖片",
        "缓存" to "快取",
        "自带" to "內建",
        "在线" to "線上",
    ) + SHARED_REGIONAL_PHRASES + listOf("暂无" to "尚無")
}
