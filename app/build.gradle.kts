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
android {
 namespace="io.exempale.xmp"
 compileSdk=36
 defaultConfig {
    applicationId="io.exempale.xmp"; minSdk=26; targetSdk=36; versionCode=57; versionName="0.57"
    manifestPlaceholders["YANDEX_CLIENT_ID"]=yandexId.ifBlank{"unconfiguredxmp"}
    buildConfigField("boolean","LOGIN_ENABLED",yandexId.isNotBlank().toString())
 }
 buildFeatures { compose=true; buildConfig=true }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }
ksp { arg("room.schemaLocation","$projectDir/schemas") }
dependencies {
 implementation(project(":provider"))
 implementation(project(":librespot"))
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
