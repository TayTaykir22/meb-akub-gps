import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
android {
    namespace = "tr.akub.field"
    compileSdk = 36
    defaultConfig {
        applicationId = "tr.akub.field"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "2.5.0"
        val config = file("google-services.json")
        if (config.exists()) {
            val json = JsonSlurper().parse(config) as Map<*, *>
            val project = json["project_info"] as Map<*, *>
            val client = (json["client"] as List<*>).map { it as Map<*, *> }.first {
                ((it["client_info"] as Map<*, *>)["android_client_info"] as? Map<*, *>)?.get("package_name") == applicationId
            }
            resValue("string","google_app_id",(client["client_info"] as Map<*, *>)["mobilesdk_app_id"] as String)
            resValue("string","google_api_key",((client["api_key"] as List<*>).first() as Map<*, *>)["current_key"] as String)
            resValue("string","project_id",project["project_id"] as String)
            resValue("string","gcm_defaultSenderId",project["project_number"] as String)
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    implementation(platform("com.google.firebase:firebase-bom:33.16.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("androidx.work:work-runtime-ktx:2.10.2")
    implementation("com.squareup.okhttp3:okhttp:3.14.9")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")
    implementation("com.google.code.gson:gson:2.12.1")
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation("net.sf.geographiclib:GeographicLib-Java:2.1")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
