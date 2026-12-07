import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // R8 mapping upload to Sentry (upload-only: instrumentation/auto-install disabled below).
    alias(libs.plugins.sentry)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localProp(key: String, default: String = ""): String =
    (localProperties.getProperty(key) ?: System.getenv(key) ?: default).trim()

// Release signing config is read from a gitignored keystore.properties file at the project root.
// If the file is missing (e.g. OSS contributor), the release variant builds unsigned.
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun keystoreProp(key: String): String? =
    keystoreProperties.getProperty(key) ?: System.getenv(key)

android {
    namespace = "com.tortugapower.audiobookplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tortugapower.audiobookplayer"
        minSdk = 28
        targetSdk = 36
        versionCode = 27
        versionName = "1.5.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"${localProp("GOOGLE_CLIENT_ID")}\"")
        buildConfigField("String", "SENTRY_DSN", "\"${localProp("SENTRY_DSN")}\"")
        buildConfigField("String", "REVENUECAT_API_KEY", "\"${localProp("REVENUECAT_API_KEY")}\"")
        // The public client id of BookPlayer's Hardcover OAuth app (no secret: a public "native" client).
        // Empty hides Hardcover's Sign In button, and Hardcover can't be connected (no API key entry).
        buildConfigField("String", "HARDCOVER_CLIENT_ID", "\"${localProp("HARDCOVER_CLIENT_ID")}\"")
    }

    flavorDimensions += "env"
    productFlavors {
        create("dev") {
            dimension = "env"
            buildConfigField(
                "String",
                "BASE_URL",
                "\"${localProp("DEV_BASE_URL", "http://10.0.2.2:5003")}\""
            )
            // Dev builds (emulators, local devices) stay out of Sentry unless a developer opts in with
            // SENTRY_DEV_REPORTING=true in local.properties: crash reproductions and chaos runs were
            // landing in the production issue list as fresh fingerprints.
            buildConfigField("boolean", "SENTRY_REPORTING", (localProp("SENTRY_DEV_REPORTING") == "true").toString())
        }
        create("prod") {
            dimension = "env"
            buildConfigField(
                "String",
                "BASE_URL",
                "\"${localProp("PROD_BASE_URL")}\""
            )
            buildConfigField("boolean", "SENTRY_REPORTING", "true")
        }
    }

    signingConfigs {
        create("release") {
            val storePath = keystoreProp("RELEASE_STORE_FILE")
            if (storePath != null) {
                storeFile = rootProject.file(storePath)
                storePassword = keystoreProp("RELEASE_STORE_PASSWORD")
                keyAlias = keystoreProp("RELEASE_KEY_ALIAS")
                keyPassword = keystoreProp("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // R8: shrink + optimize + obfuscate. The Gson wire contract survives because every
            // serialized field carries @SerializedName (pinned by SerializedNameCompletenessTest).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Only attach the signing config when the keystore is actually available.
            // Builds without keystore.properties produce an unsigned release APK.
            if (keystoreProp("RELEASE_STORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric tests that resolve real resources (the sync service's localized notification) need them
        // packaged for unit tests, as in :core.
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
        // The built-in NullSafeMutableLiveData check crashes with IncompatibleClassChangeError on
        // this AGP/Lint version (a known broken detector), which hard-fails `lintDevDebug` in CI
        // regardless of abortOnError. We don't use LiveData, so disabling it is safe.
        disable += "NullSafeMutableLiveData"
    }
}

// Upload-only Sentry integration: ship the R8 mapping so release stack traces stay readable.
// Everything else the plugin can do (bytecode instrumentation, its "runtime optimizations" rewrite
// of the SDK's class-availability checks, SDK auto-install, source context) is deliberately off —
// the runtime SDK stays the manually-initialized sentry-android dependency, unmodified.
// Without SENTRY_AUTH_TOKEN (local.properties or env) the upload is skipped and builds stay green.
sentry {
    org.set("tortuga-power")
    projectName.set("android-bookplayer")
    authToken.set(localProp("SENTRY_AUTH_TOKEN"))
    includeProguardMapping.set(localProp("SENTRY_AUTH_TOKEN").isNotEmpty())
    autoUploadProguardMapping.set(true)
    uploadNativeSymbols.set(false)
    includeSourceContext.set(false)
    ignoredBuildTypes.set(setOf("debug"))
    tracingInstrumentation {
        enabled.set(false)
    }
    runtimeOptimizations {
        enabled.set(false)
    }
    autoInstallation {
        enabled.set(false)
    }
    telemetry.set(false)
}

dependencies {

    implementation(project(":core"))
    // Transfer from Computer: the upload-only server the Transfer sheet runs (the Android port of SwiftBrowserDrop).
    implementation(project(":browserdrop"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // ProcessLifecycleOwner: the app-foreground signal that re-syncs preferences and the visible level.
    implementation(libs.androidx.lifecycle.process)
    // The sync drain (SyncDrainWorker): runs the engine when nothing else keeps the process alive
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.window)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.core.splashscreen)

    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.browser) // Auth Tab: the SSO browser leg (AuthTabWebAuthenticator)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.gson)
    implementation(libs.retrofit) // app still uses retrofit2.Response directly (CoreProcessors, PlaybackManager)
    implementation(libs.retrofit.converter.gson) // CoreProcessors builds its own Retrofit for external servers
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services)
    implementation(libs.googleid)
    implementation(libs.coil.compose)
    implementation(libs.reorderable)
    implementation(libs.billing.ktx)
    // Play In-App Review — the post-book-finish rating prompt (ReviewPromptManager).
    implementation(libs.play.review)
    implementation(libs.purchases)
    // Wear Data Layer — answers the watch's auth handoff request (WearAuthListenerService).
    implementation(libs.play.services.wearable)
    implementation(libs.sentry.android)
    implementation(libs.konfetti.compose)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media)
    // Explicit + pinned: SeekableByteSource issues raw HTTP Range requests (not through Retrofit),
    // so don't rely on okhttp arriving only as a transitive dependency.
    implementation(libs.okhttp)


    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)          // Intent-building tests (JVM)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}