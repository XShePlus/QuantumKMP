package com.xshe.quantum

import com.xshe.quantum.api.QuantumApi
import com.xshe.quantum.model.parseVoiceMessage
import com.xshe.quantum.model.activeLyricIndex
import com.xshe.quantum.model.addPlaylistEntry
import com.xshe.quantum.model.insertPlaylistEntryNext
import com.xshe.quantum.model.parseLyrics
import com.xshe.quantum.model.PlaylistEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SharedCommonTest {

    @Test
    fun playlistAddKeepsOrderAndDeduplicatesEntries() {
        val roomSong = PlaylistEntry("Same name", false)
        val exampleSong = PlaylistEntry("Same name", true)

        assertEquals(listOf(roomSong), addPlaylistEntry(listOf(roomSong), roomSong))
        assertEquals(
            listOf(roomSong, exampleSong),
            addPlaylistEntry(listOf(roomSong), exampleSong)
        )
    }

    @Test
    fun playNextMovesExistingEntryImmediatelyAfterCurrentTrack() {
        val current = PlaylistEntry("Current")
        val first = PlaylistEntry("First")
        val requested = PlaylistEntry("Requested", true)
        val queue = listOf(current, first, requested, PlaylistEntry("Last"))

        assertEquals(
            listOf(current, requested, first, PlaylistEntry("Last")),
            insertPlaylistEntryNext(queue, current, requested)
        )
    }

    @Test
    fun playNextDoesNotDuplicateTheCurrentTrack() {
        val current = PlaylistEntry("Current")
        val queue = listOf(current, PlaylistEntry("Later"))

        assertEquals(queue, insertPlaylistEntryNext(queue, current, current))
    }

    @Test
    fun mediaUrlsEncodePathSegmentsStrictly() {
        assertEquals(
            "https://example.com/api/stream/%E6%88%BF%E9%97%B4A/%E5%8D%83%E9%87%8C%E4%B9%8B%E5%A4%96%20-%20%E5%91%A8%E6%9D%B0%E4%BC%A6%26%E8%B4%B9%E7%8E%89%E6%B8%85",
            QuantumApi.getStreamUrl("example.com", "房间A", "千里之外 - 周杰伦&费玉清")
        )
        assertEquals(
            "https://example.com/api/stream_example/%E7%88%B1%EF%BC%8C%E5%BE%88%E7%AE%80%E5%8D%95%20-%20%E9%99%B6%E5%96%86",
            QuantumApi.getExampleStreamUrl("example.com", "爱，很简单 - 陶喆")
        )
        assertEquals(
            "https://example.com/api/cover/example/a%23b%3Fc%2Fd%26e",
            QuantumApi.getExampleCoverUrl("example.com", "a#b?c/d&e")
        )
        assertEquals(
            "https://example.com/api/cover/room/a%23b%3Fc%2Fd%26e",
            QuantumApi.getRoomCoverUrl("example.com", "room", "a#b?c/d&e")
        )
    }

    @Test
    fun lrcParserHandlesOffsetsFractionsAndRepeatedTimestamps() {
        val lines = parseLyrics(
            """
                [ar:Artist]
                [offset:-100]
                [00:01.5]First
                [00:02.05][00:03.250]Repeated
            """.trimIndent()
        )

        assertEquals(listOf(1400, 1950, 3150), lines.map { it.timeMs })
        assertEquals(listOf("First", "Repeated", "Repeated"), lines.map { it.text })
        assertEquals(-1, activeLyricIndex(lines, 1000))
        assertEquals(1, activeLyricIndex(lines, 2500))
    }

    @Test
    fun plainLyricsRemainReadableWithoutFakeTimestamps() {
        val lines = parseLyrics("[ar:Artist]", "Line one\n\nLine two")
        assertEquals(listOf(null, null), lines.map { it.timeMs })
        assertEquals(listOf("Line one", "Line two"), lines.map { it.text })
        assertEquals(-1, activeLyricIndex(lines, 5000))
    }

    @Test
    fun bilingualLyricsMergeOnlyChineseEnglishPairsAtTheSameTimestamp() {
        val lines = parseLyrics(
            """
                [00:10.00]你对我的想法
                [00:10.00]Maybe you think nothing at all
                [00:12.00]男：我送你离开
                [00:12.00]女：你无声黑白
                [00:15.00]Only one line
            """.trimIndent()
        )

        assertEquals(listOf(10_000, 12_000, 12_000, 15_000), lines.map { it.timeMs })
        assertEquals("你对我的想法", lines[0].text)
        assertEquals("Maybe you think nothing at all", lines[0].translation)
        assertNull(lines[1].translation)
        assertNull(lines[2].translation)
        assertEquals(2, activeLyricIndex(lines, 12_500))
    }

    @Test
    fun laggedEmbeddedTranslationsPairWithThePreviousEnglishLine() {
        val lines = parseLyrics(
            """
                [00:39.00]Make a dragon wanna retire man
                [00:41.00]暴脾气都被我的帅熄火
                [00:41.00]I'm too hot
                [00:42.00]哥就是这么性感
                [00:42.00]Hot d**n
                [00:44.00]就是这么火辣
                [00:44.00]Say my name you know who I am
                [00:45.00]高呼我的名字 你知道我是谁
            """.trimIndent()
        )

        assertEquals(listOf(39_000, 41_000, 42_000, 44_000), lines.map { it.timeMs })
        assertEquals("暴脾气都被我的帅熄火", lines[0].text)
        assertEquals("Make a dragon wanna retire man", lines[0].translation)
        assertEquals("哥就是这么性感", lines[1].text)
        assertEquals("I'm too hot", lines[1].translation)
        assertEquals("就是这么火辣", lines[2].text)
        assertEquals("Hot d**n", lines[2].translation)
        assertEquals("高呼我的名字 你知道我是谁", lines[3].text)
        assertEquals("Say my name you know who I am", lines[3].translation)
    }

    @Test
    fun untranslatedIntroDoesNotShiftOrdinarySameTimestampPairs() {
        val lines = parseLyrics(
            """
                [00:01.00]Intro
                [00:10.00]第一句
                [00:10.00]First line
                [00:12.00]第二句
                [00:12.00]Second line
                [00:14.00]第三句
                [00:14.00]Third line
            """.trimIndent()
        )

        assertEquals(listOf(1_000, 10_000, 12_000, 14_000), lines.map { it.timeMs })
        assertEquals("Intro", lines[0].text)
        assertNull(lines[0].translation)
        assertEquals("第一句", lines[1].text)
        assertEquals("First line", lines[1].translation)
    }

    @Test
    fun plainBilingualLyricsCanRenderAsTwoLinePairs() {
        val lines = parseLyrics("", "I wrote this song\n我写下了这首歌\nLast line")

        assertEquals(2, lines.size)
        assertEquals("I wrote this song", lines[0].text)
        assertEquals("我写下了这首歌", lines[0].translation)
        assertEquals("Last line", lines[1].text)
    }

    @Test
    fun serverUrlsAreNormalizedBeforeUse() {
        assertEquals("https://example.com:8443", QuantumApi.formatUrl(" example.com:8443/ "))
        assertEquals("https://example.com", QuantumApi.formatUrl("HTTPS://example.com///"))
        assertEquals("http://127.0.0.1:8080", QuantumApi.formatUrl("HTTP://127.0.0.1:8080/"))
    }

    @Test
    fun voiceMessagesRequireAnIdAndNonNegativeDuration() {
        assertEquals("voice-id", parseVoiceMessage("[voice:voice-id:1250]")?.voiceId)
        assertEquals(1250, parseVoiceMessage("[voice:voice-id:1250]")?.durationMs)
        assertNull(parseVoiceMessage("not a voice message"))
        assertNull(parseVoiceMessage("[voice::100]"))
        assertNull(parseVoiceMessage("[voice:id:-1]"))
    }
}
