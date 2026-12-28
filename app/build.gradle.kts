plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}
val arm64Only = providers.gradleProperty("arm64Only").orNull == "true"
val includeX86_64Release = providers.gradleProperty("includeX86_64Release").orNull == "true"
val knownQnnHtpArchs = listOf("V68", "V69", "V73", "V75", "V79")
val qnnHtpArchsRaw = providers.gradleProperty("qnnHtpArchs").orElse(knownQnnHtpArchs.joinToString(",")).get().trim()
val selectedQnnHtpArchs: Set<String>? = if (qnnHtpArchsRaw.equals("all", ignoreCase = true)) {
    null
} else {
    qnnHtpArchsRaw.split(',')
        .map { it.trim().uppercase() }
        .filter { it.isNotEmpty() }
        .toSet()
        .also { selected ->
            require(selected.isNotEmpty() && selected.all { it in knownQnnHtpArchs }) {
                "Unsupported qnnHtpArchs='$qnnHtpArchsRaw'; expected 'all' or comma-separated values from $knownQnnHtpArchs"
            }
        }
}
val ciBuildNumber = providers.gradleProperty("ciBuildNumber").orNull?.toIntOrNull()?.takeIf { it > 0 }
val ciBuildAttempt = providers.gradleProperty("ciBuildAttempt").orNull?.toIntOrNull()?.coerceAtLeast(1) ?: 1
val ciGitSha = providers.gradleProperty("ciGitSha").orNull?.trim()?.take(7)?.takeIf { it.matches(Regex("[0-9a-fA-F]{7}")) }
val baseVersionCode = 1
val baseVersionName = "0.1.0-dev"
val resolvedVersionCode = ciBuildNumber?.let { baseVersionCode + it * 10 + (ciBuildAttempt - 1) } ?: baseVersionCode
val ciVersionBuildMetadata = if (ciBuildNumber != null) {
    val buildTag = if (ciBuildAttempt > 1) "b$ciBuildNumber.$ciBuildAttempt" else "b$ciBuildNumber"
    if (ciGitSha != null) "+$buildTag.${ciGitSha.lowercase()}" else "+$buildTag"
} else {
    ""
}

android {
    namespace = "com.kitsunescan"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "com.kitsunescan"
        minSdk = 36
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = resolvedVersionCode
        versionName = baseVersionName
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    flavorDimensions += "runtime"
    productFlavors {
        create("standard") {
            dimension = "runtime"
            isDefault = true
            versionNameSuffix = "-standard$ciVersionBuildMetadata"
            ndk {
                abiFilters += if (arm64Only) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
            }
        }
        create("qnn") {
            dimension = "runtime"
            matchingFallbacks += listOf("qnnExperimental")
            versionNameSuffix = "-qnn$ciVersionBuildMetadata"
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }
    }
    sourceSets["androidTest"].assets.srcDir("$projectDir/schemas")
    buildFeatures.compose = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents {
    // Standard Release APKs target real ARM64 devices by default; pass -PincludeX86_64Release=true for x86_64 emulator upgrade checks.
    onVariants(selector().withFlavor("runtime" to "standard").withBuildType("release")) { variant ->
        if (!includeX86_64Release) {
            variant.packaging.jniLibs.excludes.add("**/x86_64/**")
        }
    }
    // QNN requires physical backend libraries under nativeLibraryDir; standard keeps uncompressed 16 KiB ZIP alignment.
    // Prune unused QNN GPU/legacy DSP libraries and non-target Hexagon HTP generations.
    onVariants(selector().withFlavor("runtime" to "qnn")) { variant ->
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
        if (selectedQnnHtpArchs != null) {
            variant.packaging.jniLibs.excludes.addAll(
                listOf(
                    "**/libQnnGpu.so",
                    "**/libQnnDsp.so",
                    "**/libQnnDspV66Skel.so",
                    "**/libQnnDspV66Stub.so"
                ) + knownQnnHtpArchs
                    .filterNot { it in selectedQnnHtpArchs }
                    .flatMap { arch ->
                        listOf(
                            "**/libQnnHtp${arch}Skel.so",
                            "**/libQnnHtp${arch}Stub.so"
                        )
                    }
            )
        }
    }
}
kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
room { schemaDirectory("$projectDir/schemas") }
dependencies {
    implementation(project(":engine"))
    implementation(libs.room.runtime)
    implementation(libs.mlkit.scanner)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)
    implementation(libs.android.core)
    ksp(libs.room.compiler)
    androidTestImplementation(libs.android.junit)
    androidTestImplementation(libs.android.runner)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material)
    implementation(libs.material.kolor)
    implementation(libs.compose.ui)
    implementation(libs.activity.compose)
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
