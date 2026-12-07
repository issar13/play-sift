package app.playsift.spotify

import app.playsift.player.PlayerPlaylists
import app.playsift.player.PlayerTrack
import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

const val NONE_MATCHED_MESSAGE = "None of these songs could be matched on Spotify, so no playlist was made."

/**
 * Matches the songs and makes the playlist from the ones that match for sure. Unsure songs are not decided here:
 * they are handed back for the user to add or skip later. Never touches the trash.
 */
class SendRunner(
    private val matcher: SongMatcher,
    private val publisher: PlaylistPublisher,
    private val playerPlaylists: PlayerPlaylists,
    private val clock: Clock,
    private val loadMergedTracks: suspend () -> List<PlayerTrack>,
) {
    /**
     * A failure becomes a [SavedSend] with a message, and a 429 that could not be waited out becomes a [SavedSend] with a [SendPause];
     * a cancellation is passed on so matches found so far stay cached.
     */
    suspend fun run(
        request: SendRequest,
        onProgress: suspend (done: Int, total: Int) -> Unit,
        onPublishing: suspend () -> Unit,
        onRateLimitWait: suspend (seconds: Long) -> Unit,
    ): SavedSend {
        val lookedUp = LookedUpSoFar()
        return try {
            withContext(RateLimitWaitHook(onRateLimitWait) + SendPace()) { send(request, lookedUp, onProgress, onPublishing) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: SpotifyHttpException) {
            if (exception.status == STATUS_TOO_MANY_REQUESTS) pausedSend(request, exception, lookedUp) else failedSend(request, failureText(exception))
        } catch (exception: Exception) {
            failedSend(request, failureText(exception))
        }
    }

    /** The songs a send would look up, in send order. */
    suspend fun tracksForRequest(request: SendRequest): List<PlayerTrack> {
        val source = sourceFor(request.choice, request.topCount, request.playerPlaylistId, request.playerPlaylistName)
        val mergedTracks = if (source == SendSource.TickedSongs) emptyList() else loadMergedTracks()
        val playlistSongIds = if (source is SendSource.PlayerPlaylist) playerPlaylists.songIds(source.playlistId) else emptyList()
        return tracksFor(source, mergedTracks, request.tickedTracks, playlistSongIds)
    }

    /** Written by the send as it goes, so a pause can say how far it got. */
    private class LookedUpSoFar {
        var done = 0
        var total = 0
    }

    private fun pausedSend(request: SendRequest, exception: SpotifyHttpException, lookedUp: LookedUpSoFar): SavedSend {
        val waitSeconds = exception.retryAfterSeconds ?: UNKNOWN_RETRY_AFTER_SECONDS
        val resumeAt = clock.instant().plus(Duration.ofSeconds(waitSeconds)).plus(RESUME_MARGIN)
        return emptySend(request).copy(pause = SendPause(resumeAt.toEpochMilli(), matched = lookedUp.done, total = lookedUp.total))
    }

    private suspend fun send(request: SendRequest, lookedUp: LookedUpSoFar, onProgress: suspend (Int, Int) -> Unit, onPublishing: suspend () -> Unit): SavedSend {
        val source = sourceFor(request.choice, request.topCount, request.playerPlaylistId, request.playerPlaylistName)
        val tracks = tracksForRequest(request)
        lookedUp.total = tracks.size
        val report = matcher.match(tracks) { done, total ->
            lookedUp.done = done
            onProgress(done, total)
        }
        if (report.matched.isEmpty() && report.unsure.isEmpty() && report.notFound.isEmpty()) return failedSend(request, NONE_MATCHED_MESSAGE)
        val name = source.nameFor(request.playlistName)
        val playlist = report.matched.takeIf { it.isNotEmpty() }?.let { matched ->
            onPublishing()
            publisher.publish(source, name, uniqueUris(matched))
        }
        return SavedSend(
            choice = request.choice,
            topCount = request.topCount,
            playlistName = name,
            result = SendResult(playlist, report.matched, skippedUnsure = emptyList(), notFound = report.notFound),
            unsure = report.unsure,
            playerPlaylistId = request.playerPlaylistId,
            playerPlaylistName = request.playerPlaylistName,
        )
    }
}

fun failedSend(request: SendRequest, message: String) = emptySend(request).copy(failureMessage = message)

private fun emptySend(request: SendRequest) =
    SavedSend(
        choice = request.choice,
        topCount = request.topCount,
        playlistName = request.playlistName,
        result = SendResult(playlist = null, added = emptyList(), skippedUnsure = emptyList(), notFound = emptyList()),
        unsure = emptyList(),
        playerPlaylistId = request.playerPlaylistId,
        playerPlaylistName = request.playerPlaylistName,
    )

/** Spotify sent no Retry-After, so assume an hour. */
private const val UNKNOWN_RETRY_AFTER_SECONDS = 3_600L

/** Added to Retry-After so the resumed run starts after the lockout, not at its edge. */
private val RESUME_MARGIN: Duration = Duration.ofSeconds(60)

private const val STATUS_UNAUTHORIZED = 401
private const val STATUS_FORBIDDEN = 403
private const val STATUS_TOO_MANY_REQUESTS = 429

private const val SIGNED_OUT_TEXT = "Spotify no longer accepts the sign-in. Sign out and sign in again."

/** A short reason the user can act on: signed out, no network, or Spotify refusing. */
fun failureText(exception: Exception): String =
    when {
        exception is SpotifyAuthException -> SIGNED_OUT_TEXT
        exception !is SpotifyHttpException -> "Something went wrong talking to Spotify. Check your connection and try again."
        exception.status == STATUS_UNAUTHORIZED -> SIGNED_OUT_TEXT
        exception.status == STATUS_FORBIDDEN ->
            "Spotify refused the request. Make sure your account is added to the app in the Spotify developer dashboard."
        exception.status == STATUS_TOO_MANY_REQUESTS ->
            "${pauseText(exception)} Songs matched so far are saved, so sending again picks up where this stopped."
        else -> "Spotify answered with an error (${exception.status}). Try again in a minute."
    }

/** For the picker, where nothing is being sent: a 429 only says how long to wait. */
fun pickerFailureText(exception: Exception): String =
    if (exception is SpotifyHttpException && exception.status == STATUS_TOO_MANY_REQUESTS) "${pauseText(exception)} Try again after that." else failureText(exception)

private fun pauseText(exception: SpotifyHttpException) =
    "Spotify asked Play Sift to pause for about ${exception.retryAfterSeconds?.let { minutesText(minutesToWait(it)) } ?: "a few minutes"}."

private const val SECONDS_PER_MINUTE = 60L

/** Whole minutes to wait, rounded up and at least 1. */
fun minutesToWait(seconds: Long): Long = maxOf(1L, (seconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE)

private fun minutesText(minutes: Long) = if (minutes == 1L) "1 minute" else "$minutes minutes"
