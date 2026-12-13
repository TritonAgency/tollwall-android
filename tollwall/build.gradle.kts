plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

val sdkVersion = providers.gradleProperty("tollwall.version").get()

android {
    namespace = "com.tollwall.sdk"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"$sdkVersion\"")
    }

    buildFeatures { buildConfig = true }
    resourcePrefix = "tollwall_"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }

    publishing {
        singleVariant("release") { withSourcesJar() }
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.core:core:1.13.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

// JitPack builds with -Pgroup=com.github.<owner> -Pversion=<tag> (see jitpack.yml).
val publishGroup = providers.gradleProperty("group").orElse("com.github.TritonAgency").get()
val publishVersion = providers.gradleProperty("version").orElse(sdkVersion).get()
    .let { if (it == "unspecified") sdkVersion else it }

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = publishGroup
                artifactId = "tollwall-android"
                version = publishVersion
                pom {
                    name.set("TollWall Android SDK")
                    description.set("Paywalls and entitlements for Android apps, powered by TollWall.")
                    url.set("https://github.com/TritonAgency/tollwall-android")
                    licenses {
                        license {
                            name.set("MIT License")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                }
            }
        }
    }
}
