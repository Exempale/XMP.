plugins { alias(libs.plugins.jvm); alias(libs.plugins.serialization) }
kotlin { jvmToolchain(17) }
dependencies { implementation(libs.net); implementation(libs.http); implementation(libs.json); implementation(libs.coroutines); testImplementation(libs.test) }
dependencies { testImplementation(libs.coroutines) }

dependencies { implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.25.0") }
