import org.jetbrains.kotlin.gradle.dsl.JvmTarget

val signingEnv = listOf(
        "AVNC_KEYSTORE_PATH",
        "AVNC_KEYSTORE_PASSWORD",
        "AVNC_KEY_ALIAS",
        "AVNC_KEY_PASSWORD",
).associateWith { System.getenv(it) }
val hasEnvSigning = signingEnv.values.all { !it.isNullOrBlank() }
if (signingEnv.values.any { !it.isNullOrBlank() } && !hasEnvSigning) {
    throw GradleException("Set all of AVNC_KEYSTORE_PATH, AVNC_KEYSTORE_PASSWORD, AVNC_KEY_ALIAS and AVNC_KEY_PASSWORD to sign release builds")
}

plugins {
    id("com.android.application") version "9.2.1"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.20"
    id("org.jetbrains.kotlin.plugin.parcelize") version "2.2.20"
    id("com.android.legacy-kapt") version "9.2.1"
}

android {
    namespace = "com.gaurav.avnc"

    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.gaurav.avnc.instabox"
        minSdk = 21
        targetSdk = 36
        versionCode = 59
        versionName = "3.3.1.7"

        javaCompileOptions {
            annotationProcessorOptions {
                arguments += "room.schemaLocation" to "$projectDir/roomSchema/"
            }
        }

        externalNativeBuild {
            cmake {
                arguments(
                        "-DANDROID_STL=none", // We are not using STL
                        "-DCMAKE_TOOLCHAIN_FILE=${layout.settingsDirectory}/extern/vcpkg/scripts/buildsystems/vcpkg.cmake",
                        "-DVCPKG_CHAINLOAD_TOOLCHAIN_FILE=\${ndk.moduleNdkDir}/build/cmake/android.toolchain.cmake",
                        "-DVCPKG_MANIFEST_MODE=ON"
                )

                targets("native-vnc", "vncclient")
            }
        }
    }

    sourceSets {
        getByName("androidTest").assets.directories += "$projectDir/roomSchema"
    }

    signingConfigs {
        if (hasEnvSigning) {
            create("release") {
                storeFile = file(signingEnv.getValue("AVNC_KEYSTORE_PATH")!!)
                storePassword = signingEnv.getValue("AVNC_KEYSTORE_PASSWORD")
                keyAlias = signingEnv.getValue("AVNC_KEY_ALIAS")
                keyPassword = signingEnv.getValue("AVNC_KEY_PASSWORD")
            }
        }
    }

    buildTypes {

        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = " (debug)"
        }

        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasEnvSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }

        create("ci") {
            initWith(getByName("release"))
            applicationIdSuffix = ".ci"
            versionNameSuffix = " (CI)"
            signingConfig = null
        }
    }

    buildFeatures {
        dataBinding = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            version = "3.22.1"
            path("CMakeLists.txt")
        }
    }

    bundle {
        density {
            enableSplit = false
        }
        language {
            enableSplit = false
        }
    }

    packaging {
        resources.excludes += "META-INF/LICENSE.md"
        resources.excludes += "META-INF/LICENSE-notice.md"
        resources.excludes += "META-INF/DEPENDENCIES"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_1_8
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.dynamicanimation:dynamicanimation-ktx:1.1.0")
    implementation("androidx.biometric:biometric-ktx:1.2.0-alpha05")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.3")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.9.3")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")

    val roomVersion = "2.7.2"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    kapt("androidx.room:room-compiler:$roomVersion")

    implementation("com.google.android.material:material:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.google.crypto.tink:tink-android:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.3")
    // sshlib otherwise adds desktop Tink beside security-crypto's Tink Android.
    implementation("org.connectbot:sshlib:2.2.36") {
        exclude(group = "com.google.crypto.tink", module = "tink")
    }
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    testImplementation("org.mockito:mockito-core:5.20.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-contrib:3.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit-ktx:1.3.0")
    androidTestImplementation("androidx.room:room-testing:$roomVersion")
    androidTestImplementation("io.mockk:mockk-android:1.14.5")
    androidTestImplementation("org.apache.sshd:sshd-core:2.16.0")
}