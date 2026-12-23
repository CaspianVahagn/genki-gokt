rootProject.name = "genki"

pluginManagement {
    repositories {
        gradlePluginPortal()
        // only the gokotlin modules come from JitPack (it is asked for nothing else)
        maven("https://jitpack.io") { content { includeGroupAndSubgroups("com.github.CaspianVahagn") } }
    }
    resolutionStrategy {
        eachPlugin {
            // JitPack serves the plugin as the module com.github.CaspianVahagn.gokotlin:gradle-plugin; this works whether or not it also serves the plugin marker
            if (requested.id.id == "io.github.caspianvahagn.gokotlin") {
                useModule("com.github.CaspianVahagn.gokotlin:gradle-plugin:${requested.version}")
            }
        }
    }
}

// gokotlin projects of this build: gokt add writes the include lines between the markers; keep them.
// gokt:projects begin
include("app")
include("hello-genki")
project(":hello-genki").projectDir = file("examples/hello/.genki")
include("long-genki")
project(":long-genki").projectDir = file("examples/long/.genki")
// gokt:projects end
