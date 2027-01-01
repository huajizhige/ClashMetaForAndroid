import android.databinding.tool.ext.capitalizeUS
import com.github.kr328.golang.GolangBuildTask
import com.github.kr328.golang.GolangPlugin

plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
    id("golang-android")
}

val golangSource = file("src/main/golang/native")

golang {
    sourceSets {
        create("alpha") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        create("meta") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        all {
            fileName.set("libclash.so")
            packageName.set("cfa/native")
        }
    }
}

android {
    productFlavors {
        all {
            externalNativeBuild {
                cmake {
                    arguments("-DGO_SOURCE:STRING=${golangSource}")
                    arguments("-DGO_OUTPUT:STRING=${GolangPlugin.outputDirOf(project, null, null)}")
                    arguments("-DFLAVOR_NAME:STRING=$name")
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)

    testImplementation("junit:junit:4.13.2")
}

afterEvaluate {
    tasks.withType(GolangBuildTask::class.java).forEach { task ->
        task.inputs.dir(golangSource)
        task.inputs.property("godebugMadvDontNeed", "madvdontneed=1")
        task.doFirst {
            // Go defaults debug.madvdontneed=1 only for GOOS=="linux", leaving GOOS=="android"
            // on MADV_FREE (LazyFree pages stay counted in RSS/PSS/LMK on Android 8+).
            // In c-shared libraries on Android, goenvs_unix() does not read post-fork setenv(),
            // so embed madvdontneed=1 into runtime.godebugDefault while preserving go.mod defaults.
            val cmd = task.commandLine.toMutableList()
            val goExe = cmd.firstOrNull() ?: "go"
            val pkgArg = cmd.lastOrNull() ?: "cfa/native"
            val tagsIdx = cmd.indexOf("-tags")
            val listCmd = mutableListOf(goExe, "list")
            if (tagsIdx >= 0 && tagsIdx + 1 < cmd.size) {
                listCmd.add("-tags")
                listCmd.add(cmd[tagsIdx + 1])
            }
            listCmd.add("-f")
            listCmd.add("{{.DefaultGODEBUG}}")
            listCmd.add(pkgArg)

            val defaultGodebug = runCatching {
                val pb = ProcessBuilder(listCmd)
                    .directory(task.workingDir)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                val envMap = pb.environment()
                task.environment.forEach { (k, v) -> if (v != null) envMap[k] = v.toString() }
                val proc = pb.start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                if (proc.waitFor() == 0) out else ""
            }.onFailure { err ->
                logger.warn("Failed to query DefaultGODEBUG via go list: ${err.message}")
            }.getOrDefault("")

            val madvRegex = Regex("""(^|,)madvdontneed=[^,]*""")
            val mergedGodebug = when {
                defaultGodebug.isEmpty() -> "madvdontneed=1"
                madvRegex.containsMatchIn(defaultGodebug) ->
                    defaultGodebug.replace(madvRegex, "$1madvdontneed=1")
                else -> "$defaultGodebug,madvdontneed=1"
            }
            val extraFlag = "-X=runtime.godebugDefault=$mergedGodebug"
            val ldIdx = cmd.indexOf("-ldflags")
            if (ldIdx >= 0 && ldIdx + 1 < cmd.size) {
                if (!cmd[ldIdx + 1].contains("runtime.godebugDefault")) {
                    cmd[ldIdx + 1] = "${cmd[ldIdx + 1]} $extraFlag"
                }
            } else {
                val insertAt = cmd.indexOf("-o").takeIf { idx -> idx >= 0 } ?: 2
                cmd.add(insertAt, "-ldflags")
                cmd.add(insertAt + 1, extraFlag)
            }
            task.setCommandLine(cmd)
        }
    }
}

val abis = listOf("arm64-v8a" to "Arm64V8a", "armeabi-v7a" to "ArmeabiV7a", "x86" to "X86", "x86_64" to "X8664")

androidComponents.onVariants { variant ->
    val cmakeName = if (variant.buildType == "debug") "Debug" else "RelWithDebInfo"

    abis.forEach { (abi, goAbi) ->
        tasks.configureEach {
            if (name.startsWith("buildCMake$cmakeName[$abi]")) {
                dependsOn("externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
                println("Set up dependency: $name -> externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
            }
        }
    }
}