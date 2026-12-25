plugins {
    alias(libs.plugins.android.library)
}

val media3Source = file(providers.gradleProperty("orionMedia3Source").get())
val media3Version = providers.gradleProperty("orionMedia3Version").get()
val nativeBuildDirectory = file(providers.gradleProperty("orionFfmpegBuild").get())
layout.buildDirectory.set(nativeBuildDirectory)
val decoderSource = media3Source.resolve("libraries/decoder_ffmpeg/src/main")
val nativeLibraries = file(providers.gradleProperty("orionFfmpegJni").get())
val extensionJava = layout.buildDirectory.dir("extension-java")
val extensionNotices = layout.buildDirectory.dir("extension-notices")
val copyExtensionJava = tasks.register<Sync>("copyExtensionJava") {
    from(decoderSource.resolve("java"))
    exclude("**/ExperimentalFfmpegVideoRenderer.java")
    into(extensionJava)
}
val copyExtensionNotices = tasks.register<Sync>("copyExtensionNotices") {
    into(extensionNotices)
    from(decoderSource.resolve("jni/ffmpeg/COPYING.LGPLv2.1")) {
        into("META-INF")
        rename { "LICENSE-FFmpeg-LGPL-2.1.txt" }
    }
    from(media3Source.resolve("LICENSE")) {
        into("META-INF")
        rename { "LICENSE-AndroidX-Media3.txt" }
    }
    from(file(providers.gradleProperty("orionFfmpegSourceNotice").get())) {
        into("META-INF")
    }
}

android {
    namespace = "androidx.media3.decoder.ffmpeg"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 31 }
    sourceSets.named("main") {
        manifest.srcFile(decoderSource.resolve("AndroidManifest.xml"))
        java.srcDir(extensionJava.get().asFile)
        resources.srcDir(extensionNotices.get().asFile)
        jniLibs.srcDir(nativeLibraries)
    }
}

tasks.named("preBuild") {
    dependsOn(copyExtensionJava, copyExtensionNotices)
}

dependencies {
    api("androidx.media3:media3-decoder:$media3Version")
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.annotation:annotation:1.9.1")
    compileOnly("org.checkerframework:checker-qual:3.13.0")
    compileOnly("org.jetbrains.kotlin:kotlin-annotations-jvm:1.9.0")
}
