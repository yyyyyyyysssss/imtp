plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.sqldelight) apply false
    alias(libs.plugins.android.library) apply false
}

allprojects {
    group = "org.imtp"
    version = "0.1.0-SNAPSHOT"
}
