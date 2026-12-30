package eu.clearrec.app.info

import org.junit.Assert.assertEquals
import org.junit.Test

class InfoLinksTest {
    private val site = setOf("en", "de")

    @Test
    fun `English pages have no language folder`() {
        val links = InfoLinks("clearsum", "en", site)
        assertEquals("https://clearapps.eu/clearsum/", links.website)
        assertEquals("https://clearapps.eu/clearsum/help.html", links.help)
        assertEquals("https://clearapps.eu/contact.html", links.feedback)
        assertEquals("https://clearapps.eu/", links.clearapps)
    }

    @Test
    fun `other languages open their own pages`() {
        val links = InfoLinks("clearsum", "de", site)
        assertEquals("https://clearapps.eu/de/clearsum/", links.website)
        assertEquals("https://clearapps.eu/de/clearsum/help.html", links.help)
        assertEquals("https://clearapps.eu/de/clearsum/changelog.html", links.changelog)
        assertEquals("https://clearapps.eu/de/clearsum/recommend.html", links.recommend)
        assertEquals("https://clearapps.eu/de/contact.html", links.feedback)
        assertEquals("https://clearapps.eu/de/", links.clearapps)
    }

    @Test
    fun `a language the app website lacks opens the English page, shared pages stay in the language`() {
        val links = InfoLinks("clearsum", "pt-br", site)
        assertEquals("https://clearapps.eu/clearsum/help.html", links.help)
        assertEquals("https://clearapps.eu/clearsum/", links.website)
        assertEquals("https://clearapps.eu/pt-br/contact.html", links.feedback)
    }

    @Test
    fun `privacy, imprint and terms are always English`() {
        val links = InfoLinks("clearsum", "de", site)
        assertEquals("https://clearapps.eu/clearsum/privacy.html", links.privacy)
        assertEquals("https://clearapps.eu/imprint.html", links.imprint)
        assertEquals("https://clearapps.eu/clearsum/terms.html", links.terms)
    }
}
