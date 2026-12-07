package app.playsift.spotify

import java.text.NumberFormat
import java.util.Locale

private const val SECONDS_PER_LOOKUP = 1
private const val SECONDS_PER_WHOLE_MINUTE = 60

/** What a send would cost: [alreadyMatched] songs need no search, [toLookUp] each take one search. */
data class SendCost(val alreadyMatched: Int, val toLookUp: Int)

/** For example "1,850 already matched, 150 to look up, about 3 min"; lookups take a second each, rounded up to whole minutes. */
fun costText(cost: SendCost, locale: Locale = Locale.getDefault()): String {
    val numbers = NumberFormat.getIntegerInstance(locale)
    val lookupSeconds = cost.toLookUp * SECONDS_PER_LOOKUP
    val duration = if (lookupSeconds < SECONDS_PER_WHOLE_MINUTE) "under a minute" else "about ${(lookupSeconds + SECONDS_PER_WHOLE_MINUTE - 1) / SECONDS_PER_WHOLE_MINUTE} min"
    return "${numbers.format(cost.alreadyMatched)} already matched, ${numbers.format(cost.toLookUp)} to look up, $duration"
}
