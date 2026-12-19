import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The plugin rarely changes: bump these by hand when it does, so the same APK isn't
// offered as an "update" after every launcher release.
val pluginVersionCode = 1
val pluginVersionName = "1.0.0"

android {
    namespace = "io.github.eugeniusz_gienek.fingertip.actions"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.eugeniusz_gienek.fingertip.actions"
        minSdk = 28 // the lock action needs Android 9
        targetSdk = 35
        versionCode = pluginVersionCode
        versionName = pluginVersionName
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

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}
