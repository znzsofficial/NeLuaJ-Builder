import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.HexFormat

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinAndroid)
    id("org.jetbrains.kotlin.plugin.parcelize")
}

android {
    namespace = "com.nekolaska.Builder"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.nekolaska.Builder"
        minSdk = 26
        targetSdk = 37
        versionCode = 14
        versionName = "1.3.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    applicationVariants.all {
        outputs.all {
            val currentDateTime = LocalDateTime.now()
            // 定义时间格式
            val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH_mm_ss")
            // 格式化时间并打印输出
            val formattedDateTime = currentDateTime.format(formatter)
            val ver = defaultConfig.versionName
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "Builder-$formattedDateTime-$ver.APK";
        }
    }
}

// The legacy Luaj++ JAR omits StackMapTable entries. ART accepts it; local unit tests do not.
tasks.withType<Test>().configureEach {
    jvmArgs("-noverify")
}

val luajppBaseline = file("libs/luajpp.jar")
val luajppOverlay = file("libs/luajpp-try-transfer.jar")
val luajppOverlayClasses = listOf(
    "org/luaj/Lua.class",
    "org/luaj/LuaClosure.class",
    "org/luaj/compiler/LexState.class",
    "org/luaj/compiler/FuncState.class"
)
val mergeLuajppCompiler = tasks.register<Jar>("mergeLuajppCompiler") {
    archiveFileName.set("luajpp-builder.jar")
    destinationDirectory.set(layout.buildDirectory.dir("generated/luajpp"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from(zipTree(luajppBaseline)) { exclude(luajppOverlayClasses) }
    from(zipTree(luajppOverlay)) { include(luajppOverlayClasses) }

    // Recheck the complete input JARs, including the baseline classes filtered out above.
    inputs.files(luajppBaseline, luajppOverlay)
    doFirst {
        val pinnedInputs = mapOf(
            luajppBaseline to "8045621052ffa0ed5bb25ac3fdaafcea612234c7e9cb98f7c8d76da026e9cc8c",
            luajppOverlay to "68aa5566959ea099242fea22859eb66d9180611a32f1b43d6fbb6c3f6cc5fbb4"
        )
        for ((file, expectedSha256) in pinnedInputs) {
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            val actualSha256 = HexFormat.of().formatHex(digest)
            check(actualSha256 == expectedSha256) {
                "Unexpected SHA-256 for ${file.name}: $actualSha256. See docs/BuilderMaintenance.md."
            }
        }
    }
}

dependencies {
    implementation(fileTree("libs") {
        include("*.jar")
        exclude("luajpp.jar", "luajpp-try-transfer.jar")
    })
    implementation(files(mergeLuajppCompiler.flatMap { it.archiveFile }))

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)

    //AndroidX
    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.collection)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.common)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.startup.runtime)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.transition)
    implementation(libs.androidx.window)

    //Material
    implementation(libs.material)

    implementation(libs.library)

    implementation(libs.coil)
    implementation(libs.coil.svg)
    implementation(libs.coil.gif)
}
