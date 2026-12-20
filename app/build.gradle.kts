plugins {
id("com.android.application")
id("org.jetbrains.kotlin.android")
}

android {
Namespace = "com.example.wordsearchsolver"
compileSdk = 34

defaultConfig {
applicationId = "com.example.wordsearchsolver"
minSdk = 24
targetSdk = 34
versionCode = 2
versionName = "1.1"
}

buildFeatures {
viewBinding = true
}

compileOptions {
sourceCompatibility = JavaVersion.VERSION_17
targetCompatibility = JavaVersion.VERSION_17
}

kotlinOptions {
jvmTarget = "17"
}
}

dependencies {
implementation("androidx.core:core-ktx:1.13.1")
implementation("androidx.appcompat:appcompat:1.7.0")
implementation("com.google.android.material:material:1.12.0")
implementation("com.google.mlkit:text-recognition:16.0.1")
}
