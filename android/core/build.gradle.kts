// Pure Kotlin: JMAP client, domain model and the logic that needs no Android (tested on the JVM).
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin { jvmToolchain(17) }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    api("com.squareup.okhttp3:okhttp:5.5.1")
    api("org.jsoup:jsoup:1.24.1")
    // OpenPGP and S/MIME (approved): provider, OpenPGP, CMS/PKIX.
    api("org.bouncycastle:bcprov-jdk18on:1.87")
    api("org.bouncycastle:bcpg-jdk18on:1.87")
    api("org.bouncycastle:bcpkix-jdk18on:1.87")
    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

tasks.test { useJUnitPlatform() }
