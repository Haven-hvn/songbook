plugins {
    id("ipfsmedia.android.library")
}

android {
    namespace = "haven.mobile.core.domain"
}

dependencies {
    implementation(libs.kotlinx.coroutines)
    api(libs.foc.cache)
    // `Instant` appears in MediaItem/Attestation signatures, so consumers must be able to see
    // it. As `implementation` this compiled here but broke any module that touched createdAt.
    api(libs.kotlinx.datetime)
}