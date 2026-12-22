plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.orion.network"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 31 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.smbj)
    implementation(libs.nfs.client)
}
