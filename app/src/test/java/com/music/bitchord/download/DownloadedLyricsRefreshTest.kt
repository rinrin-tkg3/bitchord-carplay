package com.music.bitchord.download

import com.music.bitchord.data.lyrics.EmbeddedLyrics
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricWord
import com.music.bitchord.data.lyrics.LyricsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadedLyricsRefreshTest {

    private val priorityOrder = listOf(
        LyricsSource.PETIT_LYRICS,
        LyricsSource.UNISON,
        LyricsSource.LRCLIB,
    )
    private val enabled = priorityOrder.toSet()

    private val plainLines = listOf(
        LyricLine(timeMs = 0L, text = "Plain line one"),
        LyricLine(timeMs = 0L, text = "Plain line two"),
    )

    private val lineSynced = listOf(
        LyricLine(timeMs = 10_000L, text = "えがおが見たくて"),
        LyricLine(timeMs = 14_500L, text = "今年も迷うの"),
    )

    private val wordSynced = listOf(
        LyricLine(
            timeMs = 10_000L,
            text = "えがおが見たくて",
            words = listOf(
                LyricWord(10_000L, 10_400L, "え"),
                LyricWord(10_400L, 10_800L, "が"),
                LyricWord(10_800L, 11_200L, "お"),
                LyricWord(11_200L, 11_600L, "が"),
                LyricWord(11_600L, 12_000L, "見"),
                LyricWord(12_000L, 12_400L, "た"),
                LyricWord(12_400L, 12_800L, "く"),
                LyricWord(12_800L, 13_200L, "て"),
            ),
        ),
        LyricLine(
            timeMs = 14_500L,
            text = "今年も迷うの",
            words = listOf(
                LyricWord(14_500L, 15_000L, "今年"),
                LyricWord(15_000L, 15_400L, "も"),
                LyricWord(15_400L, 16_000L, "迷う"),
                LyricWord(16_000L, 16_400L, "の"),
            ),
        ),
    )

    @Test
    fun needsRefreshRespectsStrictPriorityWhenSyllablePriorityOff() {
        val topSaved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
            sourceLabel = LyricsSource.PETIT_LYRICS.label,
            isSynced = true,
            isWordSynced = false,
        )
        assertFalse(
            DownloadedLyricsRefresher.needsRefresh(
                saved = topSaved,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )

        val lowerSaved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
            sourceLabel = LyricsSource.UNISON.label,
            isSynced = true,
            isWordSynced = true,
        )
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = lowerSaved,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )
    }

    @Test
    fun needsRefreshRespectsSyllablePrioritySetting() {
        val topWordSaved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
            sourceLabel = LyricsSource.PETIT_LYRICS.label,
            isSynced = true,
            isWordSynced = true,
        )
        assertFalse(
            DownloadedLyricsRefresher.needsRefresh(
                saved = topWordSaved,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )

        // Line-synced from #1 still refreshes when syllable priority is ON and a word-capable source is enabled.
        val topLineOnly = topWordSaved.copy(isWordSynced = false)
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = topLineOnly,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )

        // Word-synced from #2 (Unison) refreshes because #1 (PetitLyrics) is also word-capable.
        val secondWordSaved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
            sourceLabel = LyricsSource.UNISON.label,
            isSynced = true,
            isWordSynced = true,
        )
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = secondWordSaved,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )
    }

    @Test
    fun needsRefreshFlagsMissingUnsyncedUnknownOrDisabledSources() {
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = null,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
                    sourceLabel = LyricsSource.PETIT_LYRICS.label,
                    isSynced = false,
                    isWordSynced = false,
                ),
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
                    sourceLabel = null,
                    isSynced = true,
                    isWordSynced = true,
                ),
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )
        assertTrue(
            DownloadedLyricsRefresher.needsRefresh(
                saved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
                    sourceLabel = LyricsSource.MUSIXMATCH.label,
                    isSynced = true,
                    isWordSynced = true,
                ),
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )
    }

    @Test
    fun shouldReplaceNeverDowngradesSyncedToPlainInEitherMode() {
        val syncedSaved = DownloadedLyricsRefresher.SavedLyricsSnapshot(
            sourceLabel = LyricsSource.UNISON.label,
            isSynced = true,
            isWordSynced = false,
        )
        assertFalse(
            DownloadedLyricsRefresher.shouldReplace(
                mode = DownloadedLyricsRefresher.Mode.UPGRADE_TO_PRIORITY,
                saved = syncedSaved,
                candidateSource = LyricsSource.PETIT_LYRICS,
                candidateLines = plainLines,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )
        assertFalse(
            DownloadedLyricsRefresher.shouldReplace(
                mode = DownloadedLyricsRefresher.Mode.ALL,
                saved = syncedSaved,
                candidateSource = LyricsSource.PETIT_LYRICS,
                candidateLines = plainLines,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )
    }

    @Test
    fun shouldReplaceHonorsPriorityAndWordSyncUpgrades() {
        val unisonWord = DownloadedLyricsRefresher.SavedLyricsSnapshot(
            sourceLabel = LyricsSource.UNISON.label,
            isSynced = true,
            isWordSynced = true,
        )
        // Strict priority (syllable priority OFF): #1 PetitLyrics line-sync replaces #2 Unison.
        assertTrue(
            DownloadedLyricsRefresher.shouldReplace(
                mode = DownloadedLyricsRefresher.Mode.UPGRADE_TO_PRIORITY,
                saved = unisonWord,
                candidateSource = LyricsSource.PETIT_LYRICS,
                candidateLines = lineSynced,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = false,
            ),
        )
        // Syllable priority ON: line-sync does NOT replace existing word-sync in upgrade mode.
        assertFalse(
            DownloadedLyricsRefresher.shouldReplace(
                mode = DownloadedLyricsRefresher.Mode.UPGRADE_TO_PRIORITY,
                saved = unisonWord,
                candidateSource = LyricsSource.PETIT_LYRICS,
                candidateLines = lineSynced,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )
        // Syllable priority ON: #1 PetitLyrics word-sync DOES replace #2 Unison word-sync.
        assertTrue(
            DownloadedLyricsRefresher.shouldReplace(
                mode = DownloadedLyricsRefresher.Mode.UPGRADE_TO_PRIORITY,
                saved = unisonWord,
                candidateSource = LyricsSource.PETIT_LYRICS,
                candidateLines = wordSynced,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )
        // Mode.ALL replaces whenever candidate is synced.
        assertTrue(
            DownloadedLyricsRefresher.shouldReplace(
                mode = DownloadedLyricsRefresher.Mode.ALL,
                saved = unisonWord,
                candidateSource = LyricsSource.LRCLIB,
                candidateLines = lineSynced,
                enabledSources = enabled,
                order = priorityOrder,
                prioritizeSyllableSync = true,
            ),
        )
    }

    @Test
    fun formatEmbeddableRoundTripsSourceLabelAndWordSyncThroughEmbeddedLyrics() {
        val embeddable = DownloadedLyricsStore.formatEmbeddable(LyricsSource.PETIT_LYRICS, wordSynced)
        assertNotNull(embeddable)
        val raw = embeddable!!.enhanced ?: embeddable.plain
        assertEquals(LyricsSource.PETIT_LYRICS.label, EmbeddedLyrics.sourceOf(raw))
        val parsed = EmbeddedLyrics.linesOf(raw)
        assertNotNull(parsed)
        assertTrue(EmbeddedLyrics.isSynced(parsed!!))
        assertTrue(parsed.any { it.isWordSynced })
        assertEquals(listOf("えがおが見たくて", "今年も迷うの"), parsed.filterNot { it.isGap }.map { it.text })
    }

    @Test
    fun fileNameForUriIsDeterministicAndDistinctPerUri() {
        val a1 = DownloadedLyricsStore.fileNameForUri("content://media/external/audio/media/101")
        val a2 = DownloadedLyricsStore.fileNameForUri("content://media/external/audio/media/101")
        val b = DownloadedLyricsStore.fileNameForUri("content://media/external/audio/media/102")
        assertEquals(a1, a2)
        assertNotEquals(a1, b)
        assertTrue(a1.endsWith(".lrc"))
    }

    @Test
    fun notificationFormattingReflectsPreparingAndProgressStates() {
        val preparing = DownloadedLyricsRefresher.Progress(
            running = true,
            total = 0,
            currentTitle = "ダウンロード済み曲を確認中...",
        )
        assertEquals("歌詞の一括再取得を準備中...", BulkLyricsRefreshService.formatNotificationTitle(preparing))
        assertEquals("ダウンロード済み曲を確認中...", BulkLyricsRefreshService.formatNotificationText(preparing))

        val active = DownloadedLyricsRefresher.Progress(
            running = true,
            total = 42,
            processed = 12,
            updated = 9,
            skipped = 2,
            failed = 1,
            currentTitle = "Snow halation",
        )
        assertEquals("歌詞を再取得中 (12/42曲)", BulkLyricsRefreshService.formatNotificationTitle(active))
        assertEquals(
            "Snow halation · 更新: 9 / そのまま: 2 / 未取得: 1",
            BulkLyricsRefreshService.formatNotificationText(active),
        )
    }

    @Test
    fun formatSummaryNotesOfflineRestrictionOnlyWhenFailuresOccurredOffline() {
        val onlineDone = DownloadedLyricsRefresher.Progress(updated = 10, skipped = 5, failed = 2)
        assertEquals(
            "完了: 10曲を更新 / 5曲はそのまま / 2曲は未取得",
            DownloadedLyricsRefresher.formatSummary(onlineDone, sawOffline = false),
        )
        assertEquals(
            "完了: 10曲を更新 / 5曲はそのまま / 2曲は未取得（通信圏外またはバックグラウンド制限）",
            DownloadedLyricsRefresher.formatSummary(onlineDone, sawOffline = true),
        )
    }
}
