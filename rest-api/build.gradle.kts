import java.security.MessageDigest
import java.util.zip.ZipFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.security.DigestInputStream
import java.io.OutputStream
import org.springframework.boot.gradle.tasks.bundling.BootJar
import org.springframework.boot.gradle.tasks.run.BootRun

buildscript {
    repositories { mavenCentral() }
    dependencies {
        classpath("org.tukaani:xz:1.10")
        classpath("org.apache.commons:commons-compress:1.28.0")
    }
}

plugins {
    id("org.springframework.boot") version "4.1.1"
}

val ytDlpVersion = "2026.12.12"
val ytDlpAssets = mapOf(
    "linux-x64" to ("yt-dlp_linux" to "57fb976d662123be366065e364f0f4a8924007c2988c7b1ca3b309201333cc7a"),
    "linux-arm64" to ("yt-dlp_linux_aarch64" to "13bfe554bc33a4c476a57f95484ddc3003a67d57381002ce2193005b84cbb81a"),
    "windows-x64" to ("yt-dlp.exe" to "4ecf269cf8d492df9a1e5c8b52658a2b531bb18cb7739045229707fa3d8c76b6")
)

repositories {
    exclusiveContent {
        forRepository {
            ivy {
                name = "ffmpegReleases"
                url = uri("https://github.com/BtbN/FFmpeg-Builds/releases/download/")
                patternLayout { artifact("[revision]/[module]") }
                metadataSources { artifact() }
            }
        }
        filter { includeGroup("github.btbn") }
    }
    exclusiveContent {
        forRepository {
            ivy {
                name = "ytDlpReleases"
                url = uri("https://github.com/yt-dlp/yt-dlp/releases/download/")
                patternLayout { artifact("[revision]/[module]") }
                metadataSources { artifact() }
            }
        }
        filter { includeGroup("github.yt-dlp") }
    }
}

val ytDlp = configurations.create("ytDlp") {
    isCanBeConsumed = false
    isTransitive = false
}

val targetPlatform = providers.gradleProperty("targetPlatform").getOrElse("linux-x64")
val (assetName, expectedHash) = requireNotNull(ytDlpAssets[targetPlatform]) {
    "Unsupported targetPlatform: $targetPlatform"
}
dependencies.add(ytDlp.name, "github.yt-dlp:$assetName:$ytDlpVersion")

val prepareYtDlp = tasks.register<Sync>("prepareYtDlp") {
    val checksum = expectedHash
    val filename = assetName
    inputs.property("sha256", checksum)
    from(ytDlp)
    into(layout.buildDirectory.dir("yt-dlp/$targetPlatform"))
    rename { filename }
    filePermissions { unix("755") }
    eachFile {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), digest).use { it.copyTo(OutputStream.nullOutputStream()) }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        check(hash == checksum) { "Invalid SHA-256 for $filename" }
    }
}

val executableName = if (targetPlatform == "windows-x64") "yt-dlp.exe" else "yt-dlp"

abstract class PrepareFfmpeg : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: RegularFileProperty
    @get:Input abstract val checksum: Property<String>
    @get:Input abstract val entry: Property<String>
    @get:OutputFile abstract val binary: RegularFileProperty

    @TaskAction
    fun unpack() {
        val source = archive.get().asFile
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(source.inputStream(), digest).use {
            it.copyTo(OutputStream.nullOutputStream())
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == checksum.get()) {
            "Invalid FFmpeg archive SHA-256"
        }
        val output = binary.get().asFile
        val member = entry.get()
        output.outputStream().use { stream ->
            if (member.endsWith(".exe")) {
                ZipFile(source).use { zip -> zip.getInputStream(zip.getEntry(member)).use { it.copyTo(stream) } }
            } else {
                TarArchiveInputStream(XZInputStream(source.inputStream().buffered())).use { tar ->
                    while (true) {
                        val item = tar.nextEntry ?: error("Missing $member")
                        if (item.name == member) {
                            tar.copyTo(stream)
                            break
                        }
                    }
                }
            }
        }
        check(output.length() > 0 && (output.canExecute() || output.setExecutable(true))) { "Cannot prepare $output" }
    }
}

fun prepareFfmpeg(platform: String): TaskProvider<PrepareFfmpeg> {
    val (arch, hash) = when (platform) {
        "linux-x64" -> "linux64" to "254dbd9798cfd2248168239121a3385f06c6d41919051ebe11a5317c2ac2af5e"
        "linux-arm64" -> "linuxarm64" to "7bb6b61d7b6883f65ad77a674872e2884cbac6de4537bea9d7c99c99642c207c"
        "windows-x64" -> "win64" to "a38f0e8a61686838186ac51e7b81afe3e23a5950b5e9346b38114689da8e02bc"
        else -> error("Unsupported FFmpeg platform: $platform")
    }
    val base = "ffmpeg-n8.1.3-1018-g945159fc5b-$arch-lgpl-8.1"
    val asset = if (arch == "win64") "$base.zip" else "$base.tar.xz"
    val name = if (arch == "win64") "ffmpeg.exe" else "ffmpeg"
    val downloads = configurations.create("ffmpeg_$arch") {
        isCanBeConsumed = false
        isTransitive = false
    }
    dependencies.add(downloads.name, "github.btbn:$asset:autobuild-2026-11-30-12-45")
    val destination = layout.buildDirectory.file("ffmpeg/$platform/$name")
    return tasks.register<PrepareFfmpeg>("prepareFfmpeg_$arch") {
        archive.fileProvider(downloads.elements.map { it.single().asFile })
        checksum.set(hash)
        entry.set("$base/bin/$name")
        binary.set(destination)
    }
}

val ffmpeg = prepareFfmpeg(targetPlatform)
val hostPlatform = when {
    System.getProperty("os.name").startsWith("Windows") -> "windows-x64"
    System.getProperty("os.arch") in listOf("arm64", "aarch64") -> "linux-arm64"
    else -> "linux-x64"
}
val testFfmpeg = if (hostPlatform == targetPlatform) ffmpeg else prepareFfmpeg(hostPlatform)
tasks.named<Test>("test") {
    if (hostPlatform == targetPlatform) {
        dependsOn(prepareYtDlp)
        inputs.files(prepareYtDlp)
        systemProperty("test.ytdlp", layout.buildDirectory.file("yt-dlp/$targetPlatform/$assetName").get().asFile.absolutePath)
    }
    inputs.file(testFfmpeg.flatMap { it.binary })
    systemProperty("gluttony.ffmpeg", testFfmpeg.get().binary.get().asFile.absolutePath)
}

val distribution = tasks.register<Tar>("distribution") {
    from("yt-dlp-plugins") {
        include("**/*.py")
        into("bin/plugins")
    }
    group = "distribution"
    compression = Compression.GZIP
    archiveFileName.set("gluttony-$targetPlatform.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    from(tasks.named<BootJar>("bootJar")) { rename { "gluttony.jar" } }
    if (targetPlatform.startsWith("linux-")) {
        from(rootProject.file("deploy")) {
            include("admin/*", "gluttony.service", "telegram.conf", "README.md", "install.sh", "downloads.conf", "quota.sh", "var-lib-gluttonyquota-data.mount")
            into("deploy")
        }
        from(rootProject.file("API.md"))
        from(rootProject.file("core-api/src/main/resources/bot-messages.properties"))
    }
    from(ffmpeg) {
        into("bin")
        filePermissions { unix("755") }
    }
    from(prepareYtDlp) {
        into("bin")
        rename(".*", executableName)
        filePermissions { unix("755") }
    }
}
tasks.named("assemble") { dependsOn(distribution) }
tasks.named<BootRun>("bootRun") {
    systemProperty("gluttony.searchPlugins", file("yt-dlp-plugins").absolutePath)
    if (providers.gradleProperty("localProxy").orNull == "true") {
        for (scheme in listOf("https", "http")) {
            systemProperty("$scheme.proxyHost", "127.0.0.1")
            systemProperty("$scheme.proxyPort", "10808")
        }
        systemProperty("http.nonProxyHosts", "localhost|127.*|[::1]")
    }
    dependsOn(prepareYtDlp, ffmpeg)
    systemProperty("gluttony.ffmpeg", ffmpeg.get().binary.get().asFile.absolutePath)
    systemProperty("gluttony.ytdlp", layout.buildDirectory.file("yt-dlp/$targetPlatform/$assetName").get().asFile.absolutePath)
}

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.1.1"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    runtimeOnly("org.xerial:sqlite-jdbc:3.49.1.0")
    implementation(project(":core-api"))
    implementation(project(":license-policy"))
    implementation(project(":job-orchestrator"))
    implementation(project(":extractors:extractor-soundcloud"))
    implementation(project(":extractors:common"))
    implementation(project(":extractors:extractor-youtube"))
    implementation(project(":extractors:extractor-tiktok"))
    implementation(project(":extractors:extractor-twitter"))
    implementation(project(":extractors:extractor-instagram"))
    implementation(project(":extractors:extractor-pinterest"))
    implementation(project(":processing"))
    implementation(project(":storage"))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
