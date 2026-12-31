buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // Align R8 with Kotlin 2.5.0 metadata emitted by Miuix 0.9.5-rc06 & Kotlin 2.5.0 compiler
        classpath("com.android.tools:r8:9.5.39")
    }
}

plugins {
    id("com.android.application") version "9.1.1" apply false
    id("org.jetbrains.kotlin.jvm") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
