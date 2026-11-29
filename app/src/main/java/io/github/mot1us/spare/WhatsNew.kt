package io.github.mot1us.spare

/**
 * The short "New" and "Fixed" list Spare shows once after an update, and again under Settings › Updates.
 * It is read from assets/whats-new.txt: a "## 0.60.2" line starts a version, then "New: …" and "Fixed: …" lines.
 */
object WhatsNew {
    const val FILE = "whats-new.txt"
    /** The pop-up after an update shows at most this many versions; Settings › Updates shows them all. */
    const val SHOWN_AFTER_UPDATE = 3

    data class Release(val version: String, val added: List<String>, val fixed: List<String>)

    fun parse(text: String): List<Release> {
        val releases = mutableListOf<Release>()
        var version: String? = null
        val added = mutableListOf<String>(); val fixed = mutableListOf<String>()
        fun close() {
            version?.let { if (added.isNotEmpty() || fixed.isNotEmpty()) releases += Release(it, added.toList(), fixed.toList()) }
            version = null; added.clear(); fixed.clear()
        }
        text.lineSequence().map(String::trim).forEach { line ->
            when {
                line.startsWith("## ") -> { close(); version = line.removePrefix("## ").trim().takeIf { numbers(it) != null } }
                version == null -> Unit
                line.startsWith("New:") -> line.removePrefix("New:").trim().takeIf(String::isNotEmpty)?.let(added::add)
                line.startsWith("Fixed:") -> line.removePrefix("Fixed:").trim().takeIf(String::isNotEmpty)?.let(fixed::add)
            }
        }
        close()
        return releases.sortedWith { a, b -> compare(b.version, a.version) }
    }

    /** "0.60.2" and "0.60.2-dev" both read as 0, 60, 2; anything else is not a version. */
    private fun numbers(version: String): List<Int>? {
        val parts = VERSION.find(version)?.groupValues?.drop(1)?.map { it.toIntOrNull() } ?: return null
        return parts.filterNotNull().takeIf { it.size == 3 }
    }
    private val VERSION = Regex("""^(\d{1,9})\.(\d{1,9})\.(\d{1,9})""")

    fun compare(a: String, b: String): Int {
        val left = numbers(a) ?: return -1; val right = numbers(b) ?: return 1
        return left.zip(right).firstOrNull { (x, y) -> x != y }?.let { (x, y) -> x.compareTo(y) } ?: 0
    }

    /**
     * What to show on this start. A fresh install shows nothing (first-run setup comes first). After an update, the
     * versions since the one last shown, newest first; a TV updating from a Spare without this list ([seen] null) sees
     * this version's list only. Going back to an older version shows nothing.
     */
    fun due(releases: List<Release>, seen: String?, current: String, existingUser: Boolean): List<Release> = when {
        seen == null -> if (existingUser) releases.filter { compare(it.version, current) == 0 } else emptyList()
        compare(current, seen) <= 0 -> emptyList()
        else -> releases.filter { compare(it.version, seen) > 0 && compare(it.version, current) <= 0 }.take(SHOWN_AFTER_UPDATE)
    }

    /** Plain text for Settings › Updates: each version, then its New and Fixed lines. */
    fun text(releases: List<Release>): String = releases.joinToString("\n\n") { release ->
        (listOf("Spare ${release.version}") + section("New", release.added) + section("Fixed", release.fixed)).joinToString("\n")
    }

    private fun section(heading: String, lines: List<String>) = if (lines.isEmpty()) emptyList() else listOf(heading) + lines.map { "  •  $it" }
}
