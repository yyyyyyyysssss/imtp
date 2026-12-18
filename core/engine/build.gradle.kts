import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

val enableIos = System.getProperty("os.name").lowercase().contains("mac") ||
    findProperty("enableIos")?.toString()?.toBoolean() == true

kotlin {
    jvmToolchain(21)

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
            val sqliteTmp = layout.buildDirectory.dir("tmp/sqlite").get().asFile
            doFirst { sqliteTmp.mkdirs() }
            systemProperty("org.sqlite.tmpdir", sqliteTmp.absolutePath)
            systemProperty("java.io.tmpdir", sqliteTmp.absolutePath)
        }
    }

    if (enableIos) {
        listOf(
            iosX64(),
            iosArm64(),
            iosSimulatorArm64()
        ).forEach { target ->
            target.binaries.framework {
                baseName = "ImtpCore"
                isStatic = true
                export(project(":protocol"))
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":protocol"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.ktor.network)
            implementation(libs.ktor.network.tls)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)
            implementation(libs.okio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jvmMain.dependencies {
            implementation(libs.ktor.client.cio)
            implementation(libs.sqldelight.sqlite.driver)
            implementation(libs.sqlite.jdbc)
            implementation(libs.slf4j.api)
        }
        jvmTest.dependencies {
            implementation(libs.slf4j.simple)
        }
        if (enableIos) {
            iosMain.dependencies {
                implementation(libs.ktor.client.darwin)
                implementation(libs.sqldelight.native.driver)
            }
        }
    }
}

sqldelight {
    databases {
        create("ImtpDatabase") {
            packageName.set("org.imtp.engine.storage.db")
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:2.0.2")
            verifyMigrations.set(false)
        }
    }
}

tasks.matching { it.name.startsWith("verify") && it.name.endsWith("Migration") }.configureEach {
    onlyIf {
        file("src/commonMain/sqldelight").walkTopDown().any { it.extension == "sqm" }
    }
}
