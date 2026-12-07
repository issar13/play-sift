package app.playsift.spotify

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendRunnerTest {
    private val clock = Clock.fixed(Instant.parse("2026-11-22T00:00:00Z"), ZoneOffset.UTC)
    private val api = FakeSpotifyApi()
    private val dao = FakeSpotifyDao()
    private val playerPlaylists = FakePlayerPlaylists()
    private var mergedTrackLoads = 0
    private val runner = SendRunner(SongMatcher(api, dao, clock), PlaylistPublisher(api, dao), playerPlaylists, clock) {
        mergedTrackLoads += 1
        listOf(songTrack(1, title = "One", playCount = 30), songTrack(2, title = "Two", playCount = 20), songTrack(3, title = "Three", playCount = 10))
    }
    private val progress = mutableListOf<Pair<Int, Int>>()
    private val rateLimitWaits = mutableListOf<Long>()
    private var publishingCount = 0

    private suspend fun run(request: SendRequest) = runner.run(request, { done, total -> progress += done to total }, { publishingCount += 1 }, { seconds -> rateLimitWaits += seconds })

    @Test
    fun reportsProgressForEverySongThenPublishes() = runTest {
        api.catalogue = mapOf("One" to listOf(spotifyTrack("One")), "Two" to listOf(spotifyTrack("Two")))

        val saved = run(sendRequest(SourceChoice.TopPlayed, topCount = 3, playlistName = "My list"))

        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)
        assertEquals(1, publishingCount)
        assertEquals(listOf("My list"), api.createdNames)
        assertEquals(listOf(1L, 2L), saved.result.added.map { it.track.id })
        assertEquals(listOf(3L), saved.result.notFound.map { it.id })
        assertNull(saved.failureMessage)
    }

    @Test
    fun aPlayerPlaylistRequestSendsThePlaylistsSongsInOrder() = runTest {
        playerPlaylists.songIdsByPlaylist = mapOf(5L to listOf(3L, 1L, 3L, 42L))
        api.catalogue = mapOf("One" to listOf(spotifyTrack("One")), "Three" to listOf(spotifyTrack("Three")))

        val saved = run(sendRequest(SourceChoice.PlayerPlaylist, playlistName = "", playerPlaylistId = 5, playerPlaylistName = "Gym mix"))

        assertEquals(listOf(3L, 1L), saved.result.added.map { it.track.id })
        assertEquals(listOf("Gym mix"), api.createdNames)
        assertEquals(listOf("spotify:track:Three", "spotify:track:One"), api.replaceCalls.single().second)
        assertEquals(5L, saved.playerPlaylistId)
        assertEquals("Gym mix", saved.playerPlaylistName)
        assertEquals(SendSource.PlayerPlaylist(5, "Gym mix"), saved.source)
    }

    @Test
    fun unsureSongsAreSavedForLaterAndNotPutInThePlaylist() = runTest {
        api.catalogue = mapOf("One" to listOf(spotifyTrack("One")), "Two" to listOf(spotifyTrack("Two", durationMillis = 90_000)))

        val saved = run(sendRequest(SourceChoice.EverythingPlayed))

        assertEquals(listOf(2L), saved.unsure.map { it.track.id })
        assertEquals(listOf("spotify:track:One"), api.replaceCalls.single().second)
        assertTrue(saved.result.skippedUnsure.isEmpty())
    }

    @Test
    fun onlyUnsureMatchesMakeNoPlaylistYet() = runTest {
        api.catalogue = mapOf("Picked" to listOf(spotifyTrack("Picked", durationMillis = 90_000)))

        val saved = run(sendRequest(tickedTracks = listOf(songTrack(9, title = "Picked"))))

        assertNull(saved.result.playlist)
        assertEquals(1, saved.unsure.size)
        assertTrue(api.createdNames.isEmpty())
    }

    @Test
    fun tickedSongsAreSentWithoutReadingTheWholeLibrary() = runTest {
        api.catalogue = mapOf("Picked" to listOf(spotifyTrack("Picked")))

        run(sendRequest(tickedTracks = listOf(songTrack(9, title = "Picked"))))

        assertEquals(0, mergedTrackLoads)
    }

    @Test
    fun aBlankPlaylistNameFallsBackToTheDefault() = runTest {
        api.catalogue = mapOf("Picked" to listOf(spotifyTrack("Picked")))

        run(sendRequest(playlistName = "   ", tickedTracks = listOf(songTrack(9, title = "Picked"))))

        assertEquals(listOf("Play Sift picks"), api.createdNames)
    }

    @Test
    fun whenNothingMatchesNoPlaylistIsMadeAndTheNotFoundSongsAreKept() = runTest {
        val nowhere = songTrack(9, title = "Nowhere")

        val saved = run(sendRequest(tickedTracks = listOf(nowhere)))

        assertEquals(null, saved.failureMessage)
        assertEquals(null, saved.result.playlist)
        assertEquals(listOf(nowhere), saved.result.notFound)
        assertTrue(api.createdNames.isEmpty())
    }

    @Test
    fun aSendWithNoSongsAtAllFailsWithTheNoneMatchedMessage() = runTest {
        val saved = run(sendRequest(tickedTracks = emptyList()))

        assertEquals(NONE_MATCHED_MESSAGE, saved.failureMessage)
        assertTrue(api.createdNames.isEmpty())
    }

    @Test
    fun aForbiddenAnswerExplainsTheDashboardRequirement() = runTest {
        api.failure = SpotifyHttpException(403, "forbidden")

        val saved = run(sendRequest(tickedTracks = listOf(songTrack(9))))

        assertTrue(saved.failureMessage!!.contains("developer dashboard"))
    }

    @Test
    fun theRateLimitWaitHookHearsTheSecondsTheApiWaits() = runTest {
        api.beforeSearch = { kotlin.coroutines.coroutineContext[RateLimitWaitHook]!!.onWait(300) }

        run(sendRequest(tickedTracks = listOf(songTrack(9))))

        assertEquals(listOf(300L), rateLimitWaits)
    }

    private fun lockOutAtSecondSong(retryAfterSeconds: Long?) {
        api.catalogue = mapOf("One" to listOf(spotifyTrack("One")), "Two" to listOf(spotifyTrack("Two")), "Three" to listOf(spotifyTrack("Three")))
        api.beforeSearch = { title -> if (title == "Two") throw SpotifyHttpException(429, "locked out", retryAfterSeconds) }
    }

    @Test
    fun theSendRunsAtTheSendingPaceThatSlowsDownAfterRateLimits() = runTest {
        var paceSeen: SendPace? = null
        api.beforeSearch = { paceSeen = kotlin.coroutines.coroutineContext[SendPace] }

        run(sendRequest(tickedTracks = listOf(songTrack(9))))

        assertEquals(1_000L, paceSeen!!.gapMilliseconds)
    }

    @Test
    fun aLockoutPausesTheSendUntilItEndsPlusAMinuteAndKeepsWhatWasMatched() = runTest {
        lockOutAtSecondSong(retryAfterSeconds = 84_000)

        val saved = run(sendRequest(SourceChoice.EverythingPlayed, playlistName = "My list"))

        val expectedResumeAt = clock.instant().plusSeconds(84_060).toEpochMilli()
        assertEquals(SendPause(expectedResumeAt, matched = 1, total = 3), saved.pause)
        assertNull(saved.failureMessage)
        assertEquals("My list", saved.playlistName)
        assertTrue(saved.result.added.isEmpty())
        assertEquals(setOf("1.mp3"), dao.matches.keys.map { it.second }.toSet())
        assertTrue(api.createdNames.isEmpty())
    }

    @Test
    fun aLockoutWithoutRetryAfterPausesForAnHourPlusAMinute() = runTest {
        lockOutAtSecondSong(retryAfterSeconds = null)

        val saved = run(sendRequest(SourceChoice.EverythingPlayed))

        assertEquals(clock.instant().plusSeconds(3_660).toEpochMilli(), saved.pause!!.resumeAtEpochMillis)
    }

    @Test
    fun aLockoutWhilePublishingPausesWithEverySongMatched() = runTest {
        api.catalogue = mapOf("One" to listOf(spotifyTrack("One")), "Two" to listOf(spotifyTrack("Two")), "Three" to listOf(spotifyTrack("Three")))
        val publishLockOut = object : SpotifyApi by api {
            override suspend fun createPlaylist(name: String): SpotifyPlaylist = throw SpotifyHttpException(429, "locked out", 700)
        }
        val publishingRunner = SendRunner(SongMatcher(api, dao, clock), PlaylistPublisher(publishLockOut, dao), playerPlaylists, clock) { listOf(songTrack(1, title = "One", playCount = 3), songTrack(2, title = "Two", playCount = 2)) }

        val saved = publishingRunner.run(sendRequest(SourceChoice.EverythingPlayed), { _, _ -> }, {}, {})

        assertEquals(SendPause(clock.instant().plusSeconds(760).toEpochMilli(), matched = 2, total = 2), saved.pause)
    }

    @Test
    fun aRateLimitedSendWithoutRetryAfterSaysAFewMinutes() {
        assertTrue(failureText(SpotifyHttpException(429, "slow")).contains("pause for about a few minutes"))
    }

    @Test
    fun cancellingKeepsTheMatchesFoundSoFar() = runTest {
        api.catalogue = mapOf("One" to listOf(spotifyTrack("One")), "Two" to listOf(spotifyTrack("Two")), "Three" to listOf(spotifyTrack("Three")))
        val cancelled = failureOf<CancellationException> {
            runner.run(sendRequest(SourceChoice.EverythingPlayed), { done, _ -> if (done == 2) throw CancellationException("stop") }, {}, {})
        }

        assertNotNull(cancelled)
        assertEquals(setOf("1.mp3", "2.mp3"), dao.matches.keys.map { it.second }.toSet())
        assertTrue(api.createdNames.isEmpty())
    }
}
