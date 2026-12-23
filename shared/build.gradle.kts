// What the Android app (android/) and the desktop app (desktop/) share: UI (Compose
// Multiplatform), resources (strings, icons) and code. Source sets:
// - commonMain: code for both apps (both run on the JVM, so JDK APIs are fine). Code goes here by
//   default.
// - androidMain / jvmMain: what differs between the two (actual declarations).
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    android {
        namespace = "chat.estuary.shared"
        // 37.1, like the app's (Jetpack Compose 1.13 needs it).
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 31
        // Bytecode for Java 11, like the app's: its code inlines this module's inline functions.
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
        // Compose resources (composeResources/) reach the Android app as Android assets.
        androidResources {
            enable = true
        }
    }
    jvm()

    compilerOptions {
        // Material 3 APIs the Android app uses as stable (Google's newer material3) are still
        // marked experimental in Compose Multiplatform's material3, which trails it.
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }

    sourceSets {
        commonMain.dependencies {
            // The Rust core's Kotlin API.
            api(project(":bindings"))
            implementation(libs.kotlinx.coroutines.core)
            // Compose Multiplatform; on Android these are Google's Jetpack Compose artifacts.
            api(libs.cmp.runtime)
            api(libs.cmp.foundation)
            api(libs.cmp.ui)
            // @Preview in shared code.
            implementation(libs.cmp.ui.tooling.preview)
            api(libs.cmp.material3)
            api(libs.cmp.material.icons.core)
            // Strings and icons (composeResources/), as Res.string.… / Res.drawable.…
            api(libs.cmp.components.resources)
            // ViewModels (JetBrains' multiplatform AndroidX lifecycle; Google's on Android).
            api(libs.jb.lifecycle.viewmodel.compose)
            api(libs.jb.lifecycle.runtime.compose)
            // Navigation 3 and its list-detail scenes (JetBrains' multiplatform builds of AndroidX's).
            implementation(libs.jb.navigation3.ui)
            implementation(libs.jb.lifecycle.viewmodel.navigation3)
            implementation(libs.jb.material3.adaptive.navigation3)
            // The composer's rich-text editor (Apache-2.0).
            implementation(libs.richeditor.compose)
            // Images (Apache-2.0): avatars, photos, stickers.
            api(libs.coil.compose)
            // Colour schemes from a seed colour (the theme).
            implementation(libs.material.color.utilities)
            // Calendar arithmetic (today, yesterday, a day's start) in common code.
            api(libs.kotlinx.datetime)
            // JSON for what the app keeps in preferences (drafts, scheduled messages): the tree
            // API only, writing the same JSON the Android app always has.
            implementation(libs.kotlinx.serialization.json)
        }
        androidMain.dependencies {
            implementation(libs.androidx.core.ktx)
            // Pickers and permission prompts (activity results).
            implementation(libs.androidx.activity.compose)
            // Sign-in pages in a Custom Tab (Platform.openSignInPage).
            implementation(libs.androidx.browser)
            // Room widgets' web view (widgets/WidgetPage.android.kt).
            implementation(libs.androidx.webkit)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            // Compose for Desktop's Skia, for the icon test.
            implementation(compose.desktop.currentOs)
        }
    }
}

compose.resources {
    packageOfResClass = "chat.estuary.resources"
    // The apps use the shared strings and icons too.
    publicResClass = true
}

composeCompiler {
    // The core's records and read-only collections are values: see the file.
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("android/compose-stability.conf"))
}
