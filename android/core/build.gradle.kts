plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    // JVM build of the same ORT API the app uses on device; validates the
    // real exported model bytes (I/O contract, integrity, determinism).
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.31.0")
}

tasks.withType<Test> {
    useJUnit()
}
