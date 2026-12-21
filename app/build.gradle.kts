import com.android.build.gradle.api.ApkVariantOutput

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val buildNumber = (System.currentTimeMillis() / 1_000L - 1_577_836_800L).toInt()
val appVersionName = "1.0.$buildNumber"

android {
    namespace = "ru.local.squidproxy"
    compileSdk = 36

    signingConfigs {
        getByName("debug") {
            val debugKeystore = file("${System.getProperty("user.home")}/.android/debug.keystore")
            if (debugKeystore.exists()) {
                storeFile = debugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    defaultConfig {
        applicationId = "ru.local.squidproxy"
        minSdk = 34
        targetSdk = 36
        versionCode = buildNumber
        versionName = appVersionName
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    applicationVariants.all {
        outputs.all {
            (this as ApkVariantOutput).outputFileName = "Shmel Proxy-$appVersionName.apk"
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
}

tasks.configureEach {
    if (name.startsWith("assemble")) {
        doLast {
            val readme = rootProject.file("README.md")
            val contents = readme.readText()
            val versionLine = Regex("(?m)^Последняя собранная версия: `[^`]+`$")
            check(versionLine.containsMatchIn(contents)) {
                "README.md must contain the last-built-version line"
            }
            readme.writeText(
                versionLine.replace(contents, "Последняя собранная версия: `$appVersionName`")
            )
            if (name == "assembleDebug") {
                val apkName = "Shmel Proxy-$appVersionName.apk"
                val builtApk = rootProject.file("app/build/outputs/apk/debug/$apkName")
                check(builtApk.isFile) {
                    "Expected APK was not created: ${builtApk.absolutePath}"
                }
                val archivedApk = rootProject.file("apk-archive/$apkName")
                archivedApk.parentFile.mkdirs()
                if (!archivedApk.exists()) {
                    builtApk.copyTo(archivedApk)
                }
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    implementation(fileTree("libs") { include("*.aar") })
}
