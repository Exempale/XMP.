import java.security.MessageDigest
import java.security.cert.CertificateFactory

plugins {
 alias(libs.plugins.android)
 alias(libs.plugins.kotlin)
 alias(libs.plugins.compose)
 alias(libs.plugins.ksp)
 alias(libs.plugins.hilt)
 alias(libs.plugins.serialization)
}
val yandexId = providers.gradleProperty("XMP_YANDEX_CLIENT_ID").orElse(providers.environmentVariable("XMP_YANDEX_CLIENT_ID")).orNull?.trim().orEmpty()
require(yandexId.isEmpty() || yandexId.matches(Regex("[a-zA-Z0-9]{8,128}")))
// Only public connection settings are compiled into the APK. The bot token stays server-side.
val telegramSettings = rootProject.file(".env").takeIf { it.isFile }?.readLines()
    ?.mapNotNull { line ->
        val key = line.substringBefore('=').trim()
        if (key in setOf("XMP_TELEGRAM_URL", "XMP_TELEGRAM_PIN", "XMP_LAN_HOST", "XMP_PORT"))
            key to line.substringAfter('=', "").trim()
        else null
    }?.toMap().orEmpty()
val telegramUrl = providers.gradleProperty("XMP_TELEGRAM_URL").orNull
    ?: telegramSettings["XMP_TELEGRAM_URL"]
    ?: telegramSettings["XMP_LAN_HOST"]?.let { "https://$it:${telegramSettings["XMP_PORT"] ?: "8765"}" }
    ?: ""
val localCertificate = rootProject.file("telegram-server/data/cert.pem")
val telegramPin = providers.gradleProperty("XMP_TELEGRAM_PIN").orNull
    ?: telegramSettings["XMP_TELEGRAM_PIN"]
    ?: if (telegramSettings["XMP_TELEGRAM_URL"] == null && localCertificate.isFile) {
        val cert = localCertificate.inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
    } else ""
require(telegramUrl.isEmpty() || telegramUrl.matches(Regex("https://[a-zA-Z0-9.:-]+")))
require(telegramPin.isEmpty() || telegramPin.matches(Regex("[0-9a-fA-F]{64}")))

android {
 namespace="io.exempale.xmp"
 compileSdk=36
 defaultConfig {
    applicationId="io.exempale.xmp"; minSdk=26; targetSdk=36; versionCode=37; versionName="0.37"
    manifestPlaceholders["YANDEX_CLIENT_ID"]=yandexId.ifBlank{"unconfiguredxmp"}
    buildConfigField("boolean","LOGIN_ENABLED",yandexId.isNotBlank().toString())
    buildConfigField("String", "TELEGRAM_URL", "\"$telegramUrl\"")
    buildConfigField("String", "TELEGRAM_PIN", "\"$telegramPin\"")
 }
 buildFeatures { compose=true; buildConfig=true }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }
ksp { arg("room.schemaLocation","$projectDir/schemas") }
dependencies {
 implementation(project(":provider"))
 implementation(platform(libs.bom))
 implementation(libs.activity)
 implementation(libs.material)
 implementation(libs.icons)
 implementation(libs.life)
 implementation(libs.vm)
 implementation(libs.store)
 implementation(libs.work)
 implementation(libs.docs)
 implementation(libs.coil)
 implementation(libs.exo)
 implementation(libs.session)
 implementation(libs.db)
 implementation(libs.di)
 implementation(libs.json)
 implementation(libs.auth)
 ksp(libs.dac)
 ksp(libs.dic)
 testImplementation(libs.test)
}


