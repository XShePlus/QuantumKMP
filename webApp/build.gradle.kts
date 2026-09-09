import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.shared)

            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
        }
    }
}

// Static hosts often serve Wasm/TTF/JS without compression. The page knows how to transparently
// inflate these sidecars, so the production distribution stays small without server config.
val wasmProductionDistribution = layout.buildDirectory.dir("dist/wasmJs/productionExecutable")

tasks.named("wasmJsBrowserDistribution") {
    val distributionDirectory = wasmProductionDistribution
    doLast {
        val distribution = distributionDirectory.get().asFile

        distribution.walkTopDown()
            .filter { file ->
                file.isFile &&
                    (file.extension in setOf("wasm", "ttf") || file.name == "webApp.js")
            }
            .toList()
            .forEach { source ->
                val compressed = source.parentFile.resolve("${source.name}.gz")
                BufferedInputStream(source.inputStream()).use { input ->
                    val output = object : GZIPOutputStream(
                        BufferedOutputStream(FileOutputStream(compressed))
                    ) {
                        init {
                            def.setLevel(Deflater.BEST_COMPRESSION)
                        }
                    }
                    output.use { gzip -> input.copyTo(gzip) }
                }
                check(source.delete()) { "Unable to remove uncompressed web asset: $source" }
            }
    }
}
