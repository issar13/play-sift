package app.playsift.spotify

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SendTextsTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-11-22T10:00:00Z")

    /** Newer JDKs put a narrow no-break space before AM and PM. */
    private fun pauseText(pause: SendPause, now: Instant, zone: ZoneId, locale: Locale) =
        app.playsift.spotify.pauseText(pause, now, zone, locale).replace('\u202f', ' ').replace('\u00a0', ' ')

    private fun pauseAt(resumeAt: String) = SendPause(Instant.parse(resumeAt).toEpochMilli(), matched = 1_520, total = 2_000)

    @Test
    fun theCostLineSaysHowManyAreMatchedAndHowLongTheLookupsTake() {
        assertEquals("1,850 already matched, 150 to look up, about 3 min", costText(SendCost(1_850, 150), Locale.US))
        assertEquals("0 already matched, 60 to look up, about 1 min", costText(SendCost(0, 60), Locale.US))
        assertEquals("10 already matched, 61 to look up, about 2 min", costText(SendCost(10, 61), Locale.US))
    }

    @Test
    fun underAMinuteOfLookupsIsSaidThatWay() {
        assertEquals("100 already matched, 59 to look up, under a minute", costText(SendCost(100, 59), Locale.US))
        assertEquals("100 already matched, 0 to look up, under a minute", costText(SendCost(100, 0), Locale.US))
    }

    @Test
    fun aPauseEndingTomorrowSaysTomorrowWithTheTimeAndTheCounts() {
        val text = pauseText(pauseAt("2026-11-23T15:40:00Z"), now, zone, Locale.US)

        assertTrue(text.startsWith("Spotify paused Play Sift until 3:40"))
        assertTrue(text.endsWith(" PM tomorrow. 1,520 of 2,000 songs matched; it carries on by itself then."))
    }

    @Test
    fun aPauseEndingLaterTodaySaysToday() {
        assertTrue(pauseText(pauseAt("2026-11-22T15:40:00Z"), now, zone, Locale.US).contains(" PM today. "))
    }

    @Test
    fun aPauseEndingInTwoOrMoreDaysSaysTheWeekday() {
        assertTrue(pauseText(pauseAt("2026-11-25T15:40:00Z"), now, zone, Locale.US).contains(" PM Wednesday. "))
    }

    @Test
    fun theDayIsJudgedInThePhonesTimeZone() {
        val auckland = ZoneId.of("Pacific/Auckland")

        assertTrue(pauseText(pauseAt("2026-11-22T15:40:00Z"), now, auckland, Locale.US).contains(" AM tomorrow. "))
    }

    @Test
    fun theReadyAgainTextSaysToTapCarryOn() {
        assertEquals("Spotify is ready again. 1,520 of 2,000 songs matched. Tap Carry on to finish the send.", readyToCarryOnText(pauseAt("2026-11-22T15:40:00Z"), Locale.US))
    }
}
