package app.playsift.spotify

import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.serialization.Serializable

/**
 * A send Spotify paused with a long 429: it carries on by itself at [resumeAtEpochMillis]. [matched] of [total] songs were looked up
 * and are cached, so the resumed run only looks up the rest.
 */
@Serializable
data class SendPause(val resumeAtEpochMillis: Long, val matched: Int, val total: Int) {
    val resumeAt: Instant get() = Instant.ofEpochMilli(resumeAtEpochMillis)
}

/** For example "Spotify paused Play Sift until 3:40 PM tomorrow. 1,520 of 2,000 songs matched; it carries on by itself then." */
fun pauseText(pause: SendPause, now: Instant, zone: ZoneId, locale: Locale = Locale.getDefault()): String {
    val numbers = NumberFormat.getIntegerInstance(locale)
    val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).withZone(zone).format(pause.resumeAt)
    return "Spotify paused Play Sift until $time ${dayWord(pause.resumeAt, now, zone, locale)}. " +
        "${numbers.format(pause.matched)} of ${numbers.format(pause.total)} songs matched; it carries on by itself then."
}

/** Shown when the pause is over but the send could not start in the background and waits for a tap. */
fun readyToCarryOnText(pause: SendPause, locale: Locale = Locale.getDefault()): String {
    val numbers = NumberFormat.getIntegerInstance(locale)
    return "Spotify is ready again. ${numbers.format(pause.matched)} of ${numbers.format(pause.total)} songs matched. Tap Carry on to finish the send."
}

private fun dayWord(resumeAt: Instant, now: Instant, zone: ZoneId, locale: Locale): String {
    val resumeDay = LocalDate.ofInstant(resumeAt, zone)
    val today = LocalDate.ofInstant(now, zone)
    return when (resumeDay) {
        today -> "today"
        today.plusDays(1) -> "tomorrow"
        else -> resumeDay.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
    }
}
