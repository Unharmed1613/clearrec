package eu.clearrec.app.info

import eu.clearrec.app.R

/** Google Play services: the terms are on developer.android.com, no text to ship. */
private val AndroidSdk = InfoLicense("Android Software Development Kit License", null)

/** What the shared info page (InfoScreen.kt) shows about this app. */
val ThisApp = InfoApp(
    name = "clearrec",
    icon = R.drawable.ic_launcher_foreground,
    websiteLanguages = setOf(
        "en", "de", "ar", "es", "fr", "hi", "id", "it", "nl", "pl", "pt-br", "ru", "sl", "tr", "uk", "zh-hans", "zh-hant",
    ),
    // From `gradlew :app:dependencies --configuration releaseRuntimeClasspath`.
    libraries = listOf(
        InfoLibrary("Jetpack Compose, Material 3", Apache2),
        InfoLibrary(
            "AndroidX Activity, Annotation, Arch Core, Autofill, Collection, Concurrent, Core, CustomView, DataStore, " +
                "Emoji2, ExifInterface, Fragment, Graphics, Interpolator, Lifecycle, Loader, Media, Media3, " +
                "NavigationEvent, ProfileInstaller, Room, SavedState, SQLite, Startup, Tracing, VersionedParcelable, " +
                "ViewPager, Window, WorkManager",
            Apache2,
        ),
        InfoLibrary("Kotlin Standard Library", Apache2),
        InfoLibrary("kotlinx.atomicfu, kotlinx.coroutines, kotlinx.serialization", Apache2),
        InfoLibrary("JetBrains Annotations", Apache2),
        InfoLibrary("Guava", Apache2),
        InfoLibrary("JSpecify", Apache2),
        InfoLibrary("Okio", Apache2),
        InfoLibrary("Protocol Buffers (AndroidX DataStore)", Protobuf),
        InfoLibrary("Google Play services (Auth, Base, Basement, Fido, Tasks)", AndroidSdk),
    ),
)
