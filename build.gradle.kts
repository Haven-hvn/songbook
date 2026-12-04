plugins {
    id("com.android.application") version "9.3.3" apply false
    id("com.android.library") version "9.3.3" apply false
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
    id("com.google.devtools.ksp") version "2.3.12" apply false
    id("com.google.dagger.hilt.android") version "2.61" apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}

// Annotation processors (Hilt/Room via Dagger) read Kotlin @Metadata with the
// kotlin-metadata-jvm on their classpath. Dagger 2.61 bundles 2.3.x, which
// only reads metadata up to 2.4.0, while this build compiles with Kotlin
// 2.5.0 - so hiltJavaCompileDebug fails on every class. Force the matching
// 2.5.0 metadata reader until Dagger ships one.
subprojects {
    configurations.all {
        resolutionStrategy {
            force("org.jetbrains.kotlin:kotlin-metadata-jvm:2.5.0")
        }
    }
}
