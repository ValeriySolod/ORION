plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val playbackBundle = providers.gradleProperty("orionPlaybackBundle").map { rootProject.file(it) }.orNull
val ffmpegAar = playbackBundle?.resolve("orion-ffmpeg-release.aar")
providers.gradleProperty("orionApkBuildDirectory").orNull?.let {
    layout.buildDirectory.set(rootProject.file(it))
}

tasks.named("preBuild") {
    val requiredAar = ffmpegAar
    doFirst {
        require(requiredAar?.isFile == true) {
            "Prepare the playback dependencies with feature/playback/build-orion-android.sh"
        }
    }
}

android {
    namespace = "com.orion.hometheater"
    providers.gradleProperty("orionAndroidNdk").orNull?.let {
        ndkPath = rootProject.file(it).absolutePath
    }
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.orion.hometheater"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
    androidResources {
        // The BD-J runtime archive is compressed already; it is stored as is and unpacked on first use.
        noCompress += "zip"
    }
}

dependencies {
    ffmpegAar?.let { implementation(files(it)) }
    implementation(project(":core:storage"))
    implementation(project(":core:network"))
    implementation(project(":feature:scanner"))
    implementation(project(":feature:metadata"))
    implementation(project(":feature:library"))
    implementation(project(":feature:playback"))
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.tv.foundation)
    implementation(libs.androidx.tv.material)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
