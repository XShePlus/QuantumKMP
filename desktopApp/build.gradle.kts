import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

dependencies {
    implementation(projects.shared)

    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutinesSwing)

    implementation(libs.compose.uiToolingPreview)
    // Window.icon = painterResource(...) 需要
    implementation(libs.compose.components.resources)
}

compose.desktop {
    application {
        mainClass = "com.xshe.quantum.MainKt"

        nativeDistributions {


            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb, TargetFormat.AppImage)
            packageName = "com.xshe.quantum"
            packageVersion = "1.0.0"
        }
    }
}

// 按当前 OS 选格式（jpackage 不能跨平台）
//   Linux   → deb + AppImage
//   macOS   → dmg
//   Windows → msi
val packageForCurrentOS by tasks.registering {
    group = "compose desktop"
    description = "Builds the native distribution matching the host OS"
    val os = System.getProperty("os.name").lowercase()
    val subTasks = when {
        os.contains("mac") -> listOf("packageDmg")
        os.contains("windows") -> listOf("packageMsi")
        os.contains("linux") -> listOf("packageDeb", "packageAppImage")
        else -> error("Unsupported host OS: $os")
    }
    subTasks.forEach { dependsOn(":$it") }
}

// jpackage 打出的 AppDir 没有 .desktop 文件，appimagetool 会拒收。
// 用独立 task 而非 doLast 钩子，避开 AbstractJPackageTask 的配置缓存序列化问题。
val fixAppImageAppDir by tasks.registering {
    group = "compose desktop"
    description = "在 packageAppImage 之后补 .desktop + 图标软链，供 appimagetool 打包"
    dependsOn("packageAppImage")
    val appDirPath = layout.buildDirectory.dir("compose/binaries/main/app/com.xshe.quantum").get().asFile.absolutePath
    doLast {
        val appDir = File(appDirPath)
        if (!appDir.isDirectory) return@doLast
        val desktop = File(appDir, "com.xshe.quantum.desktop")
        if (!desktop.exists()) {
            desktop.writeText(
                """[Desktop Entry]
                  |Type=Application
                  |Name=QuantumKMP
                  |Comment=跨平台在线听歌房间
                  |Exec=com.xshe.quantum
                  |Icon=com.xshe.quantum
                  |Terminal=false
                  |Categories=AudioVideo;Audio;Network;
                  |StartupWMClass=com.xshe.quantum
                  |""".trimMargin()
            )
        }
        val icon = File(appDir, "com.xshe.quantum.png")
        val source = File(appDir, "lib/com.xshe.quantum.png")
        if (!icon.exists() && source.exists()) {
            Files.createSymbolicLink(
                icon.toPath(),
                Paths.get("lib/com.xshe.quantum.png")
            )
        }
    }
}

// 一键打包：fixAppImageAppDir 补好 .desktop / icon 后，再调 appimagetool 收尾成单文件 AppImage。
// 工具路径：APPIMAGETOOL 环境变量 → ~/appimagetool.AppImage
val bundleAppImage by tasks.registering {
    group = "compose desktop"
    description = "把 jpackage 的 AppDir 用 appimagetool 收成单文件 .AppImage"
    dependsOn("fixAppImageAppDir")
    val toolPath = System.getenv("APPIMAGETOOL")
        ?: "${System.getProperty("user.home")}/appimagetool.AppImage"
    val appDirPath = layout.buildDirectory.dir("compose/binaries/main/app/com.xshe.quantum").get().asFile.absolutePath
    val outDirPath = layout.buildDirectory.dir("compose/binaries/main/app").get().asFile.absolutePath
    doLast {
        val tool = File(toolPath)
        if (!tool.isFile) {
            throw GradleException(
                "找不到 appimagetool: $tool\n" +
                "下载到该路径或用 APPIMAGETOOL= 指向你放的位置：\n" +
                "  curl -fL -o ~/appimagetool.AppImage https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-x86_64.AppImage\n" +
                "  chmod +x ~/appimagetool.AppImage"
            )
        }
        if (!tool.canExecute()) {
            throw GradleException("appimagetool 不可执行: $tool  (chmod +x 一下)")
        }
        val outDir = File(outDirPath)
        // 清掉上次的 .AppImage，避免混淆
        outDir.listFiles()?.filter { it.name.endsWith(".AppImage") }?.forEach { it.delete() }
        logger.lifecycle("Running appimagetool on $appDirPath ...")
        val pb = ProcessBuilder(tool.absolutePath, "com.xshe.quantum")
        pb.directory(outDir)
        pb.environment()["ARCH"] = System.getenv("ARCH") ?: "x86_64"
        pb.inheritIO()
        val exitCode = pb.start().waitFor()
        if (exitCode != 0) {
            throw GradleException("appimagetool 退出码 $exitCode")
        }
        val produced = outDir.listFiles()?.firstOrNull { it.name.endsWith(".AppImage") }
        if (produced != null) {
            logger.lifecycle("AppImage 产出: $produced  (${produced.length() / 1024 / 1024} MB)")
        } else {
            throw GradleException("appimagetool 跑完没看到 .AppImage 产物，看上面 stdout 排查")
        }
    }
}