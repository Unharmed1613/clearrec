package eu.clearrec.app.info

/**
 * Where the entries of the info page lead. [language] is the folder of the app's language on the websites
 * ("en", "de", "pt-br"), [websiteLanguages] are the folders the website of this app has.
 */
class InfoLinks(app: String, language: String, websiteLanguages: Set<String>) {
    // A language the app speaks but its website does not leads to the English page.
    private val appPages = SITE + folder(if (language in websiteLanguages) language else ENGLISH) + app + "/"

    // The pages all clear apps share exist in every language of the apps.
    val clearapps = SITE + folder(language)
    val feedback = clearapps + "contact.html"

    val website = appPages
    val help = appPages + "help.html"
    val changelog = appPages + "changelog.html"
    val recommend = appPages + "recommend.html"

    // Legal pages exist in English only.
    val privacy = "$SITE$app/privacy.html"
    val imprint = SITE + "imprint.html"
    val terms = "$SITE$app/terms.html"

    val source = "https://github.com/Unharmed1613/$app"
    val developer = "https://timogenzen.de"

    private companion object {
        const val SITE = "https://clearapps.eu/"
        const val ENGLISH = "en"

        fun folder(language: String) = if (language == ENGLISH) "" else "$language/"
    }
}
