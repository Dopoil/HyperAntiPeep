import java.util.Properties

plugins {
    id("java-library")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

fun resolveAndroidJar(): File {
    val localProps = rootProject.file("local.properties")
    val sdkDirPath = if (localProps.exists()) {
        Properties().apply { localProps.inputStream().use(::load) }.getProperty("sdk.dir")
    } else {
        null
    } ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        ?: error("Android SDK directory not found in local.properties or environment")

    val platformsDir = File(sdkDirPath, "platforms")
    val preferred = listOf("android-35/android.jar", "android-36/android.jar", "android-37.0/android.jar")
        .map { File(platformsDir, it) }
        .firstOrNull { it.isFile }
    if (preferred != null) return preferred

    return platformsDir.listFiles()
        ?.mapNotNull { dir -> File(dir, "android.jar").takeIf { it.isFile } }
        ?.maxByOrNull { it.parentFile.name }
        ?: error("No android.jar found under $platformsDir")
}

dependencies {
    compileOnly(files(resolveAndroidJar()))
}
