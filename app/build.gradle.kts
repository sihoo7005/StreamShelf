import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// FFmpeg's bundled native libraries require libc++_shared.so. Copy the Android
// NDK runtime for each packaged ABI; the third-party FFmpeg artifact omits it.
val ffmpegNdkVersion = "28.2.13676358"
val sdkPath = System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: run {
        val local = rootProject.file("local.properties")
        if (local.isFile) {
            val properties = Properties()
            local.inputStream().use { properties.load(it) }
            properties.getProperty("sdk.dir")
        } else null
    }
val ffmpegCxxRoot = sdkPath?.let {
    file("$it/ndk/$ffmpegNdkVersion/toolchains/llvm/prebuilt/" +
        when {
            System.getProperty("os.name").contains("Windows", ignoreCase = true) -> "windows-x86_64"
            System.getProperty("os.name").contains("Mac", ignoreCase = true) -> "darwin-x86_64"
            else -> "linux-x86_64"
        } + "/sysroot/usr/lib")
}
val stageFfmpegCxxRuntime by tasks.registering(Sync::class) {
    val base = ffmpegCxxRoot
    if (base != null) {
        from(file("$base/aarch64-linux-android/libc++_shared.so")) {
            into("arm64-v8a")
        }
        from(file("$base/x86_64-linux-android/libc++_shared.so")) {
            into("x86_64")
        }
    }
    into(layout.buildDirectory.dir("generated/ffmpeg-cxx-runtime"))
    doFirst {
        val required = listOf(
            "aarch64-linux-android/libc++_shared.so",
            "x86_64-linux-android/libc++_shared.so"
        )
        if (base == null || required.any { !file("$base/$it").isFile }) {
            throw GradleException(
                "FFmpeg C++ runtime not found. Set ANDROID_HOME or sdk.dir " +
                "and install Android NDK $ffmpegNdkVersion with sdkmanager."
            )
        }
    }
}


android {
    namespace = "dev.streamshelf.app"
    compileSdk = 36
    ndkVersion = ffmpegNdkVersion

    defaultConfig {
        applicationId = "dev.streamshelf.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 116
        versionName = "0.10.18"
        val targetAbi = providers.gradleProperty("streamShelfAbi").orNull
        require(targetAbi == null || targetAbi in listOf("arm64-v8a", "x86_64")) {
            "streamShelfAbi must be arm64-v8a or x86_64"
        }
        ndk { abiFilters += targetAbi?.let { listOf(it) } ?: listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        jniLibs.useLegacyPackaging = true // Extract native binaries for ProcessBuilder.
    }
}

android.sourceSets.getByName("main").jniLibs.srcDir(
    layout.buildDirectory.dir("generated/ffmpeg-cxx-runtime")
)
tasks.matching {
    it.name.startsWith("merge") &&
        (it.name.endsWith("NativeLibs") || it.name.endsWith("JniLibFolders"))
}.configureEach { dependsOn(stageFfmpegCxxRuntime) }

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.media3:media3-effect:1.11.1")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
