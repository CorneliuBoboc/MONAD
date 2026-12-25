import java.io.File
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

val sherpaVersion = "2.0.4"
val sherpaAar = layout.buildDirectory.file("downloads/sherpa-onnx-$sherpaVersion.aar")
val sherpaSha256 = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"
val downloadSherpaOnnx = tasks.register("downloadSherpaOnnx") {
    outputs.file(sherpaAar)
    doLast {
        val destination = sherpaAar.get().asFile
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(FileInputStream(file)).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        if (destination.isFile && sha256(destination) == sherpaSha256) {
            return@doLast
        }

        destination.parentFile.mkdirs()
        val temporary = File(destination.parentFile, "${destination.name}.part")
        try {
            URL("https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar")
                .openStream().use { input ->
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
            val actualSha256 = sha256(temporary)
            if (actualSha256 != sherpaSha256) {
                throw GradleException(
                    "sherpa-onnx AAR checksum mismatch: expected $sherpaSha256, got $actualSha256")
            }
            Files.move(
                temporary.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}

android {
    namespace = "com.monad.diarix"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.monad.diarix"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    add("implementation", files(sherpaAar).builtBy(downloadSherpaOnnx))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")
}
