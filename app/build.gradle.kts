plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}
val hasUsbAdapter = project(":flir-e8").projectDir != rootProject.file("gradle/flir-e8-placeholder")

fun usbId(property: String): String {
    val input = providers.gradleProperty(property).orNull ?: return "-1"
    val value = if (input.startsWith("0x", ignoreCase = true)) input.substring(2).toInt(16) else input.toInt()
    require(value in 0..0xFFFF) { "$property must be a 16-bit USB identifier" }
    return value.toString()
}

android {
    namespace = "com.pairedcapture.app"
    compileSdk = libs.versions.android.sdk.get().toInt()
    defaultConfig {
        applicationId = "com.pairedcapture.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("int", "FLIR_E8_VENDOR_ID", usbId("flirE8VendorId"))
        buildConfigField("int", "FLIR_E8_PRODUCT_ID", usbId("flirE8ProductId"))
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").java.srcDir(if (hasUsbAdapter) "src/adapter/kotlin" else "src/unbound/kotlin")
    buildFeatures { compose = true; buildConfig = true }
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}
dependencies {
    implementation(project(":capture-api"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation("com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0")
    implementation("com.github.ernestp.AndroidUSBCamera:libuvc:3.6.0")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}
