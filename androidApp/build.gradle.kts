import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}
dependencies {
    implementation(project(":sharedUI"))

    implementation(libs.androidx.activity.compose)
    implementation(libs.arcore)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)

    implementation(libs.compose.uiToolingPreview)
    debugImplementation(libs.compose.uiTooling)
    testImplementation(kotlin("test-junit"))
}

// Include the original GLB without copying the USDZ or previews into the APK.
val skylineAssets = tasks.register<Sync>("skylineAssets") {
    from(rootProject.file("art/shinji/meshy-v2/ar/Shinji-AR.glb"))
    from(rootProject.file("iosApp/iosApp/Models")) { exclude("Unit01.bin") }
    into(layout.buildDirectory.dir("generated/skylineAssets"))
}
tasks.named("preBuild") { dependsOn(skylineAssets) }

android {
    sourceSets["main"].assets.directories.add(rootProject.file("shaders").absolutePath)
    sourceSets["main"].assets.directories.add(layout.buildDirectory.dir("generated/skylineAssets").get().asFile.absolutePath)
    namespace = "com.mejdi14.kmp_ar_playground"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "com.mejdi14.kmp_ar_playground"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.0"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("fixtures/skyline-replay.json"))
    val shaders = rootProject.file("shaders")
    val sphere = rootProject.file("iosApp/iosApp/Models/MputtoSphere.bin")
    val shinji = rootProject.file("art/shinji/meshy-v2/ar/Shinji-AR.glb")
    val unit = file("src/main/assets/Unit01.glb")
    inputs.files(shinji, unit)
    systemProperty("skyline.shinji", shinji.absolutePath)
    systemProperty("skyline.unit", unit.absolutePath)
    inputs.file(sphere)
    systemProperty("skyline.sphere", sphere.absolutePath)
    inputs.dir(shaders)
    systemProperty("skyline.shaders", shaders.absolutePath)
    val folder = if (name == "testDebugUnitTest") "skyline-replay" else "skyline-replay-$name"
    val replay = layout.buildDirectory.dir(folder)
    outputs.dir(replay)
    systemProperty("skyline.replayDir", replay.get().asFile.absolutePath)
}
