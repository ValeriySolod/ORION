plugins {
    alias(libs.plugins.android.library)
}

val blurayPrefix = providers.gradleProperty("orionBlurayPrefix").orNull
    ?.let { rootProject.file(it) }
    ?: layout.projectDirectory.dir("third-party/libbluray").asFile
// edge264 (BSD-3-Clause) with the MVC adapter, built by build-mvc-android.py.
val mvcPrefix = layout.projectDirectory.dir("third-party/edge264").asFile
val playbackBundle = providers.gradleProperty("orionPlaybackBundle").map { rootProject.file(it) }.orNull
val playbackAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

tasks.named("preBuild") {
    val requiredRuntimeFiles = playbackBundle?.let { bundle ->
        playbackAbis.map { bundle.resolve("assets/bdj/$it/runtime.zip") } + listOf(
            bundle.resolve("notices/OpenJDK-LICENSE-GPLv2-CPE.txt"),
            bundle.resolve("notices/OpenJDK-SOURCE.txt"),
        )
    }
    doFirst {
        require(requiredRuntimeFiles?.all { it.isFile } == true) {
            "Prepare the BD-J runtime with feature/playback/build-orion-android.sh"
        }
    }
}

android {
    namespace = "com.orion.playback"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 31 }
    buildFeatures { aidl = true }
    sourceSets.getByName("main") {
        assets.srcDir(blurayPrefix.resolve("notices"))
        listOf(blurayPrefix.resolve("assets"), mvcPrefix.resolve("notices")).forEach { assets.srcDir(it) }
        playbackBundle?.let {
            assets.srcDir(it.resolve("assets"))
            assets.srcDir(it.resolve("notices"))
        }
        mvcPrefix.resolve("jniLibs").takeIf { it.isDirectory }?.let { jniLibs.srcDir(it) }
    }
    val nativeLibraries = blurayPrefix.resolve("jniLibs")
    if (nativeLibraries.isDirectory) {
        sourceSets.getByName("main").jniLibs.srcDir(nativeLibraries)
    } else {
        defaultConfig {
            externalNativeBuild {
                cmake {
                    arguments += "-DORION_BLURAY_PREFIX=${blurayPrefix.invariantSeparatorsPath}"
                }
            }
        }
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    api(project(":core:network"))
    api(project(":feature:scanner"))
    api(libs.androidx.media3.common)
    api(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.extractor)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.annotation)
}
