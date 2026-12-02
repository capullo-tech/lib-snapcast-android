import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

plugins {
    id("maven-publish")
}

val snapcastDepsRepo = "capullo-tech/snapcast-deps"
val snapcastDepsTag = "v1.0.0"

data class PrefabDep(
    val classifier: String,
    val fileName: String,
    val sha256: String,
)

val prefabDeps = listOf(
    PrefabDep("boost",   "boost-1.85.0.aar",   "b91bf440b2400824758e81580b7aa289c59c9b516843633318db40f42ce972a1"),
    PrefabDep("flac",    "flac-1.5.0.aar",     "d24dfdc64acb4da4b1216489b45756082147062dfcecd8111d21c9be8f83aaf1"),
    PrefabDep("oboe",    "oboe-1.9.3.aar",     "0f833874ccb25cd0b4ab23eb908c1490ffb3eb761bd89aa60ff63c2f95789d22"),
    PrefabDep("ogg",     "ogg-1.3.6.aar",      "cdb4caa68645ccf935110057c6ebe3200fd53cdf4a3968a59fd1bec203030fd4"),
    PrefabDep("openssl", "openssl-3.5.10.aar", "d30a97ba5e6dbe8bf0a6d342b6d503ec1b93a3b9b1c5d4e1f56388193478dca7"),
    PrefabDep("opus",    "opus-1.5.2.aar",     "7aa0c7dfed57cb1d98f67d6c4d7f49ab730507d5a98ad9158aa17585a978e4ca"),
    PrefabDep("soxr",    "soxr-0.1.3.aar",     "154ce2b254fc3e9f3ae927c8010d5bb297b8d0d0f7ca23cee1354b331aa912c1"),
    PrefabDep("vorbis",  "vorbis-1.3.7.aar",   "6c0f8593cb95b02727d136436fdbaffaae9dc9659a0d5073b4885810fc807902"),
)

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun downloadFile(urlString: String, destFile: File) {
    val partFile = File(destFile.parentFile, "${destFile.name}.part")
    var lastError: Exception? = null
    for (attempt in 1..3) {
        try {
            var currentUrl = urlString
            var conn: HttpURLConnection? = null
            for (hop in 1..6) {
                val c = (URI(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    setRequestProperty("User-Agent", "lib-snapcast-android-gradle")
                }
                val code = c.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location")
                        ?: error("HTTP $code redirect without Location for $currentUrl")
                    c.disconnect()
                    currentUrl = URI(currentUrl).resolve(loc).toString()
                    continue
                }
                if (code !in 200..299) {
                    c.disconnect()
                    error("HTTP $code downloading $currentUrl")
                }
                conn = c
                break
            }
            val activeConn = conn ?: error("Too many redirects downloading $urlString")
            try {
                activeConn.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
            } finally {
                activeConn.disconnect()
            }
            Files.move(
                partFile.toPath(),
                destFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            return
        } catch (e: Exception) {
            partFile.delete()
            lastError = e
            if (attempt < 3) {
                logger.warn("Download attempt $attempt failed for $urlString (${e.message}); retrying...")
                Thread.sleep(attempt * 2000L)
            }
        }
    }
    throw GradleException("Failed to download $urlString after 3 attempts", lastError)
}

val overrideDir = (project.findProperty("snapcastDepsDir") as String?)?.trim()?.takeIf { it.isNotEmpty() }
val skipVerify = (project.findProperty("skipSnapcastDepsVerify") as String?)?.equals("true", ignoreCase = true) == true
val cacheDir: File = if (overrideDir != null) {
    file(overrideDir)
} else {
    File(gradle.gradleUserHomeDir, "caches/snapcast-deps/$snapcastDepsTag")
}

fun resolveDep(dep: PrefabDep): File {
    val target = File(cacheDir, dep.fileName)
    if (overrideDir != null) {
        if (!target.isFile) {
            throw GradleException("Missing local snapcast-deps artifact: ${target.absolutePath}")
        }
        if (!skipVerify) {
            val actual = sha256Hex(target)
            if (actual != dep.sha256) {
                throw GradleException(
                    "SHA-256 mismatch for ${target.absolutePath}: expected ${dep.sha256}, got $actual"
                )
            }
        }
        return target
    }

    cacheDir.mkdirs()
    if (target.isFile && sha256Hex(target) == dep.sha256) {
        return target
    }

    val url = "https://github.com/$snapcastDepsRepo/releases/download/$snapcastDepsTag/${dep.fileName}"
    logger.lifecycle("Downloading ${dep.fileName} from $snapcastDepsRepo ($snapcastDepsTag)...")
    downloadFile(url, target)

    val actual = sha256Hex(target)
    if (actual != dep.sha256) {
        target.delete()
        throw GradleException(
            "SHA-256 mismatch for downloaded ${dep.fileName}: expected ${dep.sha256}, got $actual"
        )
    }
    return target
}

val resolvedDeps: List<Pair<PrefabDep, File>> = prefabDeps.map { it to resolveDep(it) }

// Expose all Prefab AARs on the default configuration for :lib-snapcast-android.
configurations.maybeCreate("default")
resolvedDeps.forEach { (_, aarFile) ->
    artifacts.add("default", aarFile)
}

publishing {
    publications {
        create<MavenPublication>("aarPublication") {
            groupId = "tech.capullo"
            artifactId = "snapcast-deps"
            version = snapcastDepsTag.removePrefix("v")

            resolvedDeps.forEach { (dep, aarFile) ->
                artifact(aarFile) {
                    extension = "aar"
                    classifier = dep.classifier
                }
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/capullo-tech/lib-snapcast-android")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
