package io.github.mot1us.spare

import java.text.Normalizer
import java.util.Locale

/** Compare the text users see, ignoring provider spacing, punctuation and styled letters. */
object ChannelSearch {
    private val ignored = Regex("[^\\p{L}\\p{N}]+")
    fun key(value: String): String {
        // Plain ASCII needs no Unicode decomposition: lowercase letters and digits are the whole key.
        var ascii = true
        for (c in value) if (c.code >= 128) { ascii = false; break }
        if (ascii) {
            val out = StringBuilder(value.length)
            for (c in value) if (c in 'a'..'z' || c in '0'..'9') out.append(c) else if (c in 'A'..'Z') out.append(c + 32)
            return out.toString()
        }
        return ignored.replace(Normalizer.normalize(value, Normalizer.Form.NFKD).lowercase(Locale.ROOT), "")
    }
    fun matches(name: String, query: String) = Query(query).matches(key(name))

    /**
     * What was typed: the whole text as one key, or every word of it anywhere, in any order ("nba raptors" finds
     * "NBA 05: Raptors vs. Rockets", "main event sky" finds "Sky Sports Main Event"). One word matches as before.
     */
    class Query(text: String) {
        val key = key(text)
        val words: List<String> = text.split(separators).map(::key).filter { it.isNotEmpty() }.distinct()
        /** The longest word: the most selective one for an index lookup. */
        val anchor: String get() = if (words.size > 1) words.maxBy { it.length } else key
        fun matches(target: String) = key.isEmpty() || target.contains(key) || words.size > 1 && words.all { target.contains(it) }
        /** A name that matches on its own, or words split between the name and its category ("uk news bbc"). */
        fun matches(name: String, group: String) = matches(name) || matches(group) || words.size > 1 && words.all { name.contains(it) || group.contains(it) }
    }
    private val separators = Regex("[^\\p{L}\\p{N}]+")
}
