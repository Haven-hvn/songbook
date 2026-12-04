plugins {
    id("ipfsmedia.android.library")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "haven.mobile.core.cache"
}

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":core-wallet"))
    implementation(libs.foc.cache)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines)
    implementation("com.google.dagger:hilt-android:2.61")
    implementation("com.jakewharton.timber:timber:5.0.1")
    ksp("com.google.dagger:hilt-compiler:2.61")
}