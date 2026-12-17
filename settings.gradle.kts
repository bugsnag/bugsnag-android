pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

plugins {
    id("com.gradle.develocity") version "4.6.1"
}

develocity {
    buildScan {
        termsOfUseUrl = "https://gradle.com/help/legal-terms-of-use"
        termsOfUseAgree = "yes"
        // Develocity publishes every build by default; only publish when --scan is passed,
        // matching the behaviour of the old Gradle Enterprise plugin.
        publishing.onlyIf { false }
    }
}

include(
    ":bugsnag-android",
    ":bugsnag-android-core",
    ":bugsnag-android-http-api",
    ":bugsnag-plugin-android-anr",
    ":bugsnag-plugin-android-exitinfo",
    ":bugsnag-plugin-android-ndk",
    ":bugsnag-plugin-react-native",
    ":bugsnag-plugin-android-apphang",
    ":bugsnag-plugin-android-okhttp",
    ":bugsnag-benchmarks"
)
