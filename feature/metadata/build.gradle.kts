plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.orion.metadata"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 31 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    api(project(":feature:scanner"))
}
