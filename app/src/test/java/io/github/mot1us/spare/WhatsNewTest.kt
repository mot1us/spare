package io.github.mot1us.spare

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WhatsNewTest {
    private val sample = """
        # A comment line, and a stray line before any version, are ignored.
        New: not part of any version
        ## 0.9.0
        New: Older feature
        ## 0.10.1
        Fixed: A fix
        New: A feature
        Fixed: Another fix
        ## 0.10.0
        ## not a version
        New: belongs to no version
        ## 0.11.0-dev
        New: Newest
    """.trimIndent()

    @Test fun readsVersionsNewestFirstWithTheirNewAndFixedLines() {
        val releases = WhatsNew.parse(sample)
        assertEquals("A version with no lines is left out", listOf("0.11.0-dev", "0.10.1", "0.9.0"), releases.map { it.version })
        assertEquals(listOf("A feature"), releases[1].added)
        assertEquals(listOf("A fix", "Another fix"), releases[1].fixed)
        assertEquals(listOf("Older feature"), releases[2].added)
    }

    @Test fun comparesVersionsByNumberAndIgnoresTheDebugSuffix() {
        assertTrue(WhatsNew.compare("0.10.0", "0.9.9") > 0)
        assertEquals(0, WhatsNew.compare("0.60.2-dev", "0.60.2"))
        assertTrue(WhatsNew.compare("1.0.0", "0.99.99") > 0)
        assertTrue("Something that is not a version sorts first", WhatsNew.compare("soon", "0.1.0") < 0)
    }

    @Test fun showsWhatChangedSinceTheLastListOnlyAfterAnUpdate() {
        val releases = WhatsNew.parse(sample)
        assertEquals("A fresh install goes to setup instead", emptyList<WhatsNew.Release>(), WhatsNew.due(releases, null, "0.10.1", existingUser = false))
        assertEquals("Updating from a Spare without the list shows this version only", listOf("0.10.1"),
            WhatsNew.due(releases, null, "0.10.1-dev", existingUser = true).map { it.version })
        assertEquals("Skipped versions are listed too", listOf("0.11.0-dev", "0.10.1"), WhatsNew.due(releases, "0.9.0", "0.11.0", true).map { it.version })
        assertEquals("Once shown, it stays closed", emptyList<WhatsNew.Release>(), WhatsNew.due(releases, "0.10.1", "0.10.1-dev", true))
        assertEquals("Going back to an older version shows nothing", emptyList<WhatsNew.Release>(), WhatsNew.due(releases, "0.11.0", "0.10.1", true))
        val many = (1..6).map { WhatsNew.Release("1.0.$it", listOf("Change $it"), emptyList()) }.reversed()
        assertEquals("The pop-up keeps to the latest few", listOf("1.0.6", "1.0.5", "1.0.4"), WhatsNew.due(many, "0.1.0", "1.0.6", true).map { it.version })
    }

    @Test fun settingsTextListsEachVersionWithItsHeadings() {
        val text = WhatsNew.text(WhatsNew.parse(sample).drop(1).take(1))
        assertEquals("Spare 0.10.1\nNew\n  •  A feature\nFixed\n  •  A fix\n  •  Another fix", text)
    }

    @Test fun theShippedListHasThisVersionInShortPlainLines() {
        val file = File("src/main/assets/${WhatsNew.FILE}")
        val releases = WhatsNew.parse(file.readText())
        assertTrue("whats-new.txt needs an entry for ${BuildConfig.VERSION_NAME}", releases.any { WhatsNew.compare(it.version, BuildConfig.VERSION_NAME) == 0 })
        assertEquals("Newest first", releases.first().version, releases.maxWithOrNull { a, b -> WhatsNew.compare(a.version, b.version) }!!.version)
        releases.flatMap { it.added + it.fixed }.forEach { assertTrue("Keep each line short: $it", it.length <= 120) }
    }
}
