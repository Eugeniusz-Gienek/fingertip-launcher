import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Bump both for every release (F-Droid and Android go by versionCode).
val launcherVersionCode = 3
val launcherVersionName = "1.2.0"

android {
    namespace = "io.github.eugeniusz_gienek.fingertip"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.eugeniusz_gienek.fingertip"
        minSdk = 33
        targetSdk = 35
        versionCode = launcherVersionCode
        versionName = launcherVersionName
    }

    // Release signing comes from the environment (GitHub secrets in CI, or your own shell).
    // Without it the release APK is simply unsigned, which is what F-Droid wants: it signs itself.
    val keystore = System.getenv("SIGNING_KEYSTORE")?.let { file(it) }?.takeIf { it.isFile }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = keystore
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Lets Android offer a per-app language (Settings → Apps → Fingertip Launcher → Language)
    // built from the values-xx folders; resources.properties says the default is English.
    androidResources {
        generateLocaleConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // Robolectric smoke tests run in CI before every build (simulated Android, no phone needed).
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    // Only talks to the Shizuku app, if that's installed and you choose to start the helper with it.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Failing tests print their whole stack trace in the CI log (the report artifact isn't always reachable).
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
    }
}
