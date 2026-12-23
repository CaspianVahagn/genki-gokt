plugins {
    id("io.github.caspianvahagn.gokotlin") version "0.17.0-alpha"
}

// the gokt compiler (com.github.CaspianVahagn.gokotlin:cli) and the Kotlin build tools resolve from here
repositories {
    mavenCentral()
    maven("https://jitpack.io") { content { includeGroupAndSubgroups("com.github.CaspianVahagn") } }
}
