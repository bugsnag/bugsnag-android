plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
    google()
}

gradlePlugin {
    plugins {
        register("bugsnag-jni-link-table-plugin") {
            id = "bugsnag-jni-link-table-plugin"
            implementationClass = "com.bugsnag.android.gradle.JNILinkTablePlugin"
        }
    }
}

dependencies {
    compileOnly(gradleApi())
    implementation(libs.android.gradle.api) {
        // Since AGP 9, gradle-api has a runtime dependency on the full AGP plugin. Leaking it
        // onto the build script classpath clashes with the versioned plugins { } declarations.
        exclude(group = "com.android.tools.build", module = "gradle")
    }
}
