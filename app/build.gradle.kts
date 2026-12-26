plugins {
 alias(libs.plugins.android)
 alias(libs.plugins.compose)
 alias(libs.plugins.ksp)
 alias(libs.plugins.hilt)
 alias(libs.plugins.serialization)
}
val yandexId = providers.gradleProperty("XMP_YANDEX_CLIENT_ID").orElse(providers.environmentVariable("XMP_YANDEX_CLIENT_ID")).orNull?.trim().orEmpty()
require(yandexId.isEmpty() || yandexId.matches(Regex("[a-zA-Z0-9]{8,128}")))
android {
 ndkVersion = "27.2.12479018"
 namespace="io.exempale.xmp"
 compileSdk { version = release(37) { minorApiLevel = 1 } }
 defaultConfig {
    applicationId="io.exempale.xmp"; minSdk=26; targetSdk=37; versionCode=71; versionName="0.71"
    for (field in listOf("SPOTIFY_ID", "SOUNDCLOUD_ID", "SOUNDCLOUD_TOKEN_URL")) {
        val key = "XMP_" + field.replace("_ID", "_CLIENT_ID")
        val value = providers.gradleProperty(key).orElse(providers.environmentVariable(key)).orNull.orEmpty().trim()
        require(value.matches(Regex("[a-zA-Z0-9_:/.-]*")))
        buildConfigField("String", field, "\"" + value + "\"")
    }
    manifestPlaceholders["appAuthRedirectScheme"]="io.exempale.xmp"
    manifestPlaceholders["YANDEX_CLIENT_ID"]=yandexId.ifBlank{"unconfiguredxmp"}
    buildConfigField("boolean","LOGIN_ENABLED",yandexId.isNotBlank().toString())
 }
 sourceSets["main"].assets.directories.add("build/speech/assets")
 sourceSets["main"].jniLibs.directories.add("build/speech/libs")
 androidResources.noCompress.add("bin")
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
 implementation(libs.appauth)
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

// Hilt 2.61 pulls a metadata reader older than the Kotlin compiler used here.
configurations.configureEach {
    if (name.startsWith("hiltAnnotationProcessor")) {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin" && requested.name == "kotlin-metadata-jvm") {
                useVersion(libs.versions.kt.get())
            }
        }
    }
}

val speechSdk = androidComponents.sdkComponents.sdkDirectory
val prepareVoice = tasks.register<Exec>("prepareVoice") {
    inputs.dir("speech")
    outputs.dirs("build/speech/assets", "build/speech/libs")
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3",
        "speech/prepare.py", speechSdk.get().asFile.absolutePath)
}
tasks.named("preBuild") { dependsOn(prepareVoice) }
