import java.util.Properties

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
val releaseSigningFile = file(providers.gradleProperty("cherySigningProperties")
    .orElse(providers.environmentVariable("CHERY_SIGNING_PROPERTIES"))
    .getOrElse(System.getProperty("user.home") + "/.android/chery-control-release/signing.properties"))
val releaseCredentials = Properties().apply {
    if (releaseSigningFile.isFile) releaseSigningFile.inputStream().use { load(it) }
}
// Map keys are read from local/CI configuration; never stored in the repository.
val mapConfigFile = file(providers.environmentVariable("CHERY_MAP_PROPERTIES")
    .getOrElse(System.getProperty("user.home") + "/.android/chery-control-release/maps.properties"))
val mapCredentials = Properties().apply { if(mapConfigFile.isFile) mapConfigFile.inputStream().use {load(it)} }
fun webMapKey(): String = providers.environmentVariable("CHERY_AMAP_WEB_KEY")
    .getOrElse(mapCredentials.getProperty("amapWebKey", "")).also {
        require(it.isEmpty() || Regex("[A-Za-z0-9]{16,128}").matches(it)) {"Invalid local Web map key configuration"}
    }
fun webMapServiceHost(): String = providers.environmentVariable("CHERY_AMAP_WEB_SERVICE_HOST")
    .getOrElse(mapCredentials.getProperty("amapWebServiceHost", "")).also {
        require(it.isEmpty() || Regex("https://[A-Za-z0-9.-]+(?::443)?/_AMapService").matches(it)) {"Web map serviceHost must be an HTTPS proxy URL ending in /_AMapService"}
    }

val bundledVehicleSDKVersion = rootProject.file("../sdk/chery-vehicle-sdk/android/VERSION").readText().trim().also {
    require(Regex("[0-9]+\\.[0-9]+\\.[0-9]+").matches(it)) {"Invalid bundled vehicle SDK version"}
}
val bluetoothKeyEnabled = providers.gradleProperty("cheryBluetoothKey").map(String::toBoolean).getOrElse(true)
android {
    namespace = "io.github.cherycontrol"
    compileSdk = 35
    defaultConfig {
        applicationId = "cn.wfsever.cherycontrol"
        minSdk = 26
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = providers.gradleProperty("cheryVersionCode").map(String::toInt).getOrElse(1_000_076)
        versionName = providers.gradleProperty("cheryVersionName").getOrElse("0.5.29")
        resValue("string", "vehicle_sdk_version", bundledVehicleSDKVersion)
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    if (bluetoothKeyEnabled) {
        sourceSets["main"].java.srcDir("../bluetooth-key/src")
        sourceSets["debug"].manifest.srcFile("../bluetooth-key/AndroidManifest.xml")
        sourceSets["release"].manifest.srcFile("../bluetooth-key/AndroidManifest.xml")
        sourceSets["test"].java.srcDir("../bluetooth-key/test")
        sourceSets["androidTest"].java.srcDir("../bluetooth-key/androidTest")
        sourceSets["main"].res.srcDir("../bluetooth-key/res")
        sourceSets["debug"].assets.srcDir("../bluetooth-key/assets")
        sourceSets["release"].assets.srcDir("../bluetooth-key/assets")
    } else {
        sourceSets["main"].java.srcDir("src/noBle/java")
    }
    sourceSets["test"].resources.srcDir("../../sdk/chery-vehicle-sdk/android/src/main/assets")
    sourceSets["test"].resources.srcDir("../../sdk/chery-vehicle-sdk/android/src/test/resources")
    signingConfigs {
        create("release") {
            storeFile = file(releaseCredentials.getProperty("storeFile",
                System.getProperty("user.home") + "/.android/chery-control-release/chery-control-release.p12"))
            storePassword = releaseCredentials.getProperty("storePassword")
            keyAlias = releaseCredentials.getProperty("keyAlias", "chery-control")
            keyPassword = releaseCredentials.getProperty("keyPassword")
            storeType = "PKCS12"
        }
    }
    buildTypes {
        debug {
            // Local UI validation keeps the original certificate; map rendering still needs a Web Key.
            if(providers.gradleProperty("cheryMapValidation").orNull=="true") signingConfig=signingConfigs.getByName("release")
            resValue("string", "amap_web_key", webMapKey())
            resValue("string", "amap_web_service_host", webMapServiceHost())
        }
        release {
            resValue("string", "amap_web_key", webMapKey())
            resValue("string", "amap_web_service_host", webMapServiceHost())
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
}
dependencies {
    if (bluetoothKeyEnabled) implementation(project(":chery-bluetooth-key"))
    implementation(project(":chery-sdk"))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val verifyReleaseMapConfiguration by tasks.registering {
    doLast {check(webMapKey().isNotBlank() && webMapServiceHost().isNotBlank()) {"Release Web map configuration missing: configure amapWebKey and HTTPS amapWebServiceHost in private maps.properties"}}
}
tasks.matching {it.name=="packageRelease"}.configureEach {dependsOn(verifyReleaseMapConfiguration)}
