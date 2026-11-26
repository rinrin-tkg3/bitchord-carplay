package com.music.bitchord.playback

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry

/**
 * Most AutoPlay-suggested tracks kept queued ahead of the current one at once.
 * Matches YouTube Music's real Up Next / Radio batch size so the queue advances
 * cleanly through YouTube Music's own continuation chain without re-seeding loops.
 */
const val MAX_QUEUED_AUTOPLAY = 25

/**
 * Carries YouTube Music's active Up Next radio / automix continuation state across
 * queue top-ups so AutoPlay follows the exact server-side YouTube Music recommendation
 * stream instead of restarting `RDAMVM<current>` from scratch on every track.
 */
data class AutoplayRadioSession(
    val seedVideoId: String,
    val playlistId: String? = null,
    val continuation: String? = null,
    val automixPlaylistId: String? = null,
    val automixParams: String? = null,
    val preferVideo: Boolean = false,
)

data class AutoplayBatch(
    val songs: List<Song>,
    val nextSession: AutoplayRadioSession?,
)

/**
 * Whether AutoPlay is on for the music this device is playing.
 */
fun autoplayEnabledFor(party: ListenTogether.State, localPreference: Boolean): Boolean =
    if (party.inParty) party.playback.autoplayEnabled else localPreference

/**
 * The one device in a party that tops the queue up, or null if there is none.
 */
fun autoplaySupplierId(party: ListenTogether.State): String? {
    if (!party.inParty) return null
    val host = party.members.firstOrNull { it.isHost && it.connected }?.memberId
    if (party.hostOnlyControl) return host
    return host ?: party.members.asSequence()
        .filter { it.connected }
        .minByOrNull { it.memberId }
        ?.memberId
}

/**
 * Whether AutoPlay should forget its last seed and try the current track again.
 */
fun autoplayQueueNeedsRefresh(
    enabled: Boolean,
    repeatAll: Boolean,
    currentIndex: Int,
    itemCount: Int,
    loadInProgress: Boolean,
): Boolean = enabled &&
    !repeatAll &&
    !loadInProgress &&
    currentIndex >= 0 &&
    currentIndex == itemCount - 1

/**
 * Finds the YouTube id that should seed AutoPlay for a song. Module tracks do not
 * carry YouTube ids, so they are matched on YouTube before the radio request.
 */
suspend fun youtubeSeedFor(song: Song): String? {
    if (SourceRegistry.parseTrackKey(song.videoId) == null) return song.videoId
    val target = TrackMatcher.targetOf(song)
    val query = TrackMatcher.queries(target).firstOrNull() ?: return null
    return YtMusicRepository.search(query, SearchFilter.SONGS)
        .getOrNull()
        ?.filterIsInstance<SearchResult.Track>()
        ?.map { it.song }
        ?.let { TrackMatcher.best(it, target) }
        ?.videoId
}

/**
 * Loads the next batch of AutoPlay songs using YouTube Music's EXACT server-side
 * Up Next / Radio continuation & automix algorithm (no artificial per-artist caps,
 * no local re-ranking — only deduplicating tracks already in [existing]).
 */
suspend fun loadAutoplayBatch(
    existing: List<Song>,
    seedSong: Song,
    session: AutoplayRadioSession? = null,
    limit: Int = MAX_QUEUED_AUTOPLAY,
): Result<AutoplayBatch> {
    val seed = youtubeSeedFor(seedSong) ?: return Result.success(AutoplayBatch(emptyList(), null))
    val videos = session?.preferVideo
        ?: (seedSong.isVideo && seed == seedSong.videoId && !MusicOnlyPlayback.isActive())

    // 1. Continue the active YouTube Music radio/automix chain when available
    val pageResult = when {
        session?.continuation != null ->
            YtMusicRepository.radioContinuation(
                token = session.continuation,
                playlistId = session.playlistId,
                preferVideo = videos,
            )
        session?.automixPlaylistId != null ->
            YtMusicRepository.radioAutomix(
                playlistId = session.automixPlaylistId,
                params = session.automixParams,
                preferVideo = videos,
            )
        else ->
            YtMusicRepository.radioPage(seed, preferVideo = videos)
    }

    var page = pageResult.getOrElse { return Result.failure(it) }
    var extra = QueueBuilder.extendExact(existing, page.songs, limit)

    // 2. If the continuation token returned only already-played songs, step into automix
    //    (if offered by YT Music) or open a fresh radio page for the current seed track.
    if (extra.isEmpty() && page.automixPlaylistId != null && page.automixPlaylistId != session?.automixPlaylistId) {
        val automixPage = YtMusicRepository.radioAutomix(
            playlistId = page.automixPlaylistId!!,
            params = page.automixParams,
            preferVideo = videos,
        ).getOrNull()
        if (automixPage != null) {
            page = automixPage
            extra = QueueBuilder.extendExact(existing, page.songs, limit)
        }
    }

    if (extra.isEmpty() && session != null) {
        val freshPage = YtMusicRepository.radioPage(seed, preferVideo = videos).getOrNull()
        if (freshPage != null) {
            page = freshPage
            extra = QueueBuilder.extendExact(existing, page.songs, limit)
        }
    }

    val nextSession = if (page.continuation != null || page.automixPlaylistId != null) {
        AutoplayRadioSession(
            seedVideoId = session?.seedVideoId ?: seed,
            playlistId = page.playlistId ?: session?.playlistId,
            continuation = page.continuation,
            automixPlaylistId = page.automixPlaylistId,
            automixParams = page.automixParams,
            preferVideo = videos,
        )
    } else {
        null
    }

    val tagged = extra.map {
        it.copy(
            radioName = seedSong.radioName,
            playbackSource = seedSong.playbackSource,
            playbackSourceType = seedSong.playbackSourceType,
            playbackSourceId = seedSong.playbackSourceId,
        ).asQueueEntry(QueueTier.AUTOPLAY)
    }
    return Result.success(AutoplayBatch(songs = tagged, nextSession = nextSession))
}

/**
 * Loads, de-duplicates and resolves one AutoPlay batch using YouTube Music's exact
 * radio ordering (used by explicit radio start and callers that don't track a session).
 */
suspend fun loadAutoplayTracks(
    existing: List<Song>,
    seedSong: Song,
    limit: Int = MAX_QUEUED_AUTOPLAY,
): Result<List<Song>> = loadAutoplayBatch(
    existing = existing,
    seedSong = seedSong,
    session = null,
    limit = limit,
).map { it.songs }
