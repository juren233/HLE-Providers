/* Copyright 2026 juren233 */

package com.tencent.qqmusicplayerprocess.songinfo.definition

class ID3(
    private val title: String,
    private val album: String,
    private val artist: String,
) {
    override fun toString(): String = "[title=$title, album=$album, artist=$artist]"
}
