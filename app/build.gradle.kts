import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Machine-specific settings: SDK path, where the signing key and the Play bundles live.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "eu.clearrec.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "eu.clearrec.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "1.3"

        // How the cloud services know the app, see CloudConfig. Without them a service is not offered.
        fun cloud(name: String) = providers.gradleProperty("cloud.$name").getOrElse("")
        buildConfigField("String", "KOOFR_CLIENT_ID", "\"${cloud("koofrClientId")}\"")
        buildConfigField("String", "KOOFR_CLIENT_SECRET", "\"${cloud("koofrClientSecret")}\"")
        buildConfigField("String", "DROPBOX_APP_KEY", "\"${cloud("dropboxAppKey")}\"")
        buildConfigField("boolean", "GOOGLE_DRIVE", "${cloud("googleDrive") == "true"}")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // Upload key for Google Play, which signs the delivered app with its own key.
        // Key and password are kept outside the repo: appSigning.keystoreProperties in local.properties
        // names the file with storeFile (relative to that file), passwords and alias.
        // Without that entry release builds are left unsigned; if the file is missing, too, but with a warning.
        val releaseProps = localProperties.getProperty("appSigning.keystoreProperties")?.let { file(it) }
        if (releaseProps != null && releaseProps.exists()) {
            val p = Properties()
            releaseProps.inputStream().use { p.load(it) }
            create("release") {
                storeFile = releaseProps.resolveSibling(p.getProperty("storeFile"))
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        } else if (releaseProps != null) {
            logger.warn(
                "WARNING: release builds are not signed, because the file named by appSigning.keystoreProperties " +
                    "in local.properties does not exist: $releaseProps\n" +
                    "Write the path with / instead of \\, which is lost in a properties file.",
            )
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            // Own package id, so the debug build installs next to a store version.
            applicationIdSuffix = ".debug"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources { generateLocaleConfig = true }

    // android.util.Log exists only as a shell in JVM tests.
    testOptions { unitTests.isReturnDefaultValues = true }
}

ksp {
    arg("room.generateKotlin", "true")
    // Kept in the repo, so that a later migration can be tested against it.
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.datastore.preferences)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.work.runtime)
    // Access to Google Drive; the other services sign in in the browser.
    implementation(libs.play.services.auth)

    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    // Android's own is only a shell in JVM tests.
    testImplementation(libs.json)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

// Copy the Play Store app bundle to playStore.bundleDir from local.properties, else to apk/,
// named with version name and code (clearrec-1.1-2.aab).
val copyReleaseBundle = tasks.register<Copy>("copyReleaseBundle") {
    from(layout.buildDirectory.dir("outputs/bundle/release")) { include("*.aab") }
    into(localProperties.getProperty("playStore.bundleDir")?.let { file(it) } ?: rootProject.file("apk"))
    rename { "clearrec-${android.defaultConfig.versionName}-${android.defaultConfig.versionCode}.aab" }
}
tasks.matching { it.name == "bundleRelease" }.configureEach { finalizedBy(copyReleaseBundle) }
