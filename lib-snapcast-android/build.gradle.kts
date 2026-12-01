plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    id("maven-publish")
}

android {
    namespace = "tech.capullo.lib_snapcast_android"
    compileSdk = 35

    defaultConfig {
        minSdk = 23

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                fun boolProp(name: String, default: Boolean = true): String {
                    val raw = project.findProperty(name)?.toString()?.trim()?.lowercase()
                    val enabled = when (raw) {
                        null, "" -> default
                        "true", "1", "on", "yes" -> true
                        "false", "0", "off", "no" -> false
                        else -> default
                    }
                    return if (enabled) "ON" else "OFF"
                }

                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DBUILD_ANDROID_JNI=ON",
                    "-DBUILD_SERVER=ON",
                    "-DBUILD_CLIENT=ON",
                    "-DBUILD_TESTS=OFF",
                    "-DBUILD_WITH_FLAC=${boolProp("buildWithFlac")}",
                    "-DBUILD_WITH_VORBIS=${boolProp("buildWithVorbis")}",
                    "-DBUILD_WITH_OPUS=${boolProp("buildWithOpus")}",
                    "-DBUILD_WITH_SSL=${boolProp("buildWithSsl")}",
                )
                cppFlags += listOf("-std=c++17")
                val configuredAbis = (project.findProperty("abiFilters") as String?)
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?: listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
                abiFilters += configuredAbis
            }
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
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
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
        prefab = true
    }
    ndkVersion = "25.1.8937393"
}

dependencies {

    implementation(project(mapOf("path" to ":snapcast-deps")))
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

fun getSnapcastGitTag(): String =
    ProcessBuilder("git", "describe", "--tags")
        .directory(file("${rootDir}/lib-snapcast-android/src/main/cpp/snapcast"))
        .start()
        .inputStream
        .bufferedReader().readText().trim()
        .removePrefix("v")

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "tech.capullo"
            artifactId = "lib-snapcast-android"
            version = "0.34.0"

            afterEvaluate {
                from(components["release"])
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/capullo-tech/lib-snapcast-android")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}