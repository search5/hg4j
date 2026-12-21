import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.JavaLibrary

plugins {
    `java-library`
    // Publishes to Maven Central through the Central Publisher Portal. Sonatype ships no official Gradle plugin, so this uses the widely adopted vanniktech plugin.
    // Namespace (io.github.search5) verification and User Token issuance are done separately on central.sonatype.com; the token goes into mavenCentralUsername and
    // mavenCentralPassword in ~/.gradle/gradle.properties. The signing key lives in the same file and must never be committed to the repository.
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "io.github.search5.hg4j"
version = "1.2.0"

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

repositories { mavenCentral() }

dependencies {
    api("org.jspecify:jspecify:1.0.0")
    compileOnly("jakarta.servlet:jakarta.servlet-api:6.1.0")
    implementation("org.bouncycastle:bcpg-jdk18on:1.87")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.apache.sshd:sshd-core:2.20.1")
    implementation("org.apache.sshd:sshd-common:2.20.1")
    implementation("com.github.luben:zstd-jni:1.6.0-1")
    implementation("org.tukaani:xz:1.12") // xz compressor for the txz archive format (S11 9.3); the JDK has none

    testImplementation("jakarta.servlet:jakarta.servlet-api:6.1.0") // needed when JUnit scans the apiusage classes
    // Tests against a real servlet container (S06 follow-up). Test-only; nothing leaks onto the product classpath.
    testImplementation("org.apache.tomcat.embed:tomcat-embed-core:11.0.25") { exclude(group = "org.apache.tomcat", module = "tomcat-annotations-api") }
    testImplementation("jakarta.annotation:jakarta.annotation-api:3.0.0") // stands in for tomcat-annotations-api, which is excluded above; provides the same API
    testImplementation("org.eclipse.jetty:jetty-server:12.1.12")
    testImplementation("org.eclipse.jetty.ee11:jetty-ee11-servlet:12.1.12") {
        exclude(group = "org.eclipse.jetty", module = "jetty-jmx")
        exclude(group = "org.eclipse.jetty", module = "jetty-util-ajax")
    }
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("net.bytebuddy:byte-buddy:1.18.11") // pinned to a version that is available, since the 1.18.3 required by assertj is not
    testImplementation("org.junit.platform:junit-platform-launcher") // also used at compile time (vectors.CasefoldLauncher)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

// The distribution must not contain the records that name the original source (docs/) or the expected-output generation scripts (vectors/, test sources).
// The jar holds only the main output plus the META-INF entries below. Anything added later (sources jar, publishing config) must also stay within src/main (BUILD.md, "Distribution").
// Ship LICENSE, NOTICE and the full texts of dependency licenses with every distributable artifact (the jar, and the sources/javadoc jars if they are produced).
tasks.withType<Jar>().configureEach {
    metaInf {
        from(layout.projectDirectory.file("LICENSE"))
        from(layout.projectDirectory.file("NOTICE"))
        from(layout.projectDirectory.dir("licenses")) { into("licenses") }
    }
}

// Public API documentation: internal packages are not documented. doclint runs everything except -missing, matching the design-skeleton check (0 errors, 0 warnings).
tasks.withType<Javadoc>().configureEach {
    (options as StandardJavadocDocletOptions).encoding = "UTF-8"
    exclude("**/internal/**")
    (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:all,-missing", "-quiet")
    (options as StandardJavadocDocletOptions).addBooleanOption("Werror", true)
    // Block tags for call-outs, named as in the JDK: what callers need to know (apiNote), and implementation caveats (implSpec, implNote).
    (options as StandardJavadocDocletOptions).tags("apiNote:a:API Note:", "implSpec:a:Implementation Requirements:", "implNote:a:Implementation Note:")
}

// Temporary directories and expected-output data used by the tests all live inside this project.
val vectorsDir = layout.projectDirectory.dir("vectors").asFile.absolutePath
val testTmpDir = layout.buildDirectory.dir("tmp/test-vectors").get().asFile.absolutePath
// Number of test classes run in parallel (capped at 2 by the resource policy). Use -Ptest.forks=1 to run serially.
val testForks = (findProperty("test.forks") ?: "2").toString().toInt().coerceIn(1, 2)
tasks.withType<Test>().configureEach {
    inputs.file(layout.projectDirectory.file("NOTICE")) // read by the NOTICE consistency test: a change re-runs the tests
    inputs.file(layout.projectDirectory.file("LICENSE"))
    inputs.dir(layout.projectDirectory.dir("licenses"))
    // Remove copies of the zstd-jni native library left behind by crashed child JVMs, before and after the tests.
    val dropNativeCopies = Action<Task> { File(testTmpDir).listFiles { f -> f.name.startsWith("libzstd-jni-") }?.forEach { it.delete() } }
    doFirst(dropNativeCopies)
    doLast(dropNativeCopies)
    dependsOn(tasks.jar) // NoticeLicenseBundleTest reads the distribution jar
    doFirst {
        File(testTmpDir).mkdirs()
        // read by the NOTICE consistency test: "group:name:version" of every dependency (transitive included) that the product runtimeClasspath actually resolved
        systemProperty("hg4j.runtime.deps", configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts
            .map { "${it.moduleVersion.id.group}:${it.moduleVersion.id.name}:${it.moduleVersion.id.version}" }.sorted().joinToString(","))
        systemProperty("hg4j.notice.file", layout.projectDirectory.file("NOTICE").asFile.absolutePath)
        systemProperty("hg4j.jar.file", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    }
    systemProperty("hg4j.vectors.dir", vectorsDir)
    systemProperty("java.io.tmpdir", testTmpDir)
    environment("LC_ALL", "C.UTF-8") // decode file names as UTF-8 (the non-ASCII names in S01)
}

// Fast unit tests: excludes the large-input tests (tag heavy), and the other special-purpose tags below.
// Runs test classes in parallel across two JVMs. Tests tagged serial are run separately by serialTest (reasons are listed in BUILD.md).
tasks.test {
    useJUnitPlatform { excludeTags("heavy", "measure", "serial", "slow") }
    dependsOn("compileKotlinCheck") // KotlinUsageTest reads the compiled Kotlin classes
    maxParallelForks = testForks
    finalizedBy("slowTest", "serialTest")
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Classes whose expected-output replay takes minutes each (tag slow). Gradle's maxParallelForks deals classes to the two JVMs round-robin, so if the big classes
// land on one side, that JVM runs nearly serially to the end (measured: 6 classes almost serial). So this group runs in a single JVM and lets JUnit hand
// classes to whichever worker is free (parallelism 2). Each class uses only its own temp directory, temp ports and separate hg processes (see the checklist in BUILD.md).
val slowTest by tasks.registering(Test::class) {
    description = "느린 정답 재생 시험(태그 slow, JUnit 클래스 병렬 $testForks)"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("slow") }
    maxParallelForks = 1
    if (testForks > 1) {
        systemProperty("junit.jupiter.execution.parallel.enabled", "true")
        systemProperty("junit.jupiter.execution.parallel.mode.default", "same_thread")
        systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
        systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
        systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", testForks.toString())
        systemProperty("junit.jupiter.execution.parallel.config.fixed.max-pool-size", testForks.toString())
        // Start the biggest first so the run ends evenly (@Order 1=S14, 2=S08Remote, 3=S07, ...)
        systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\$OrderAnnotation")
    }
    mustRunAfter(tasks.test)
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Serial-only tests (tag serial): run in a single JVM so that timing measurements and external daemons never overlap with other tests.
val serialTest by tasks.registering(Test::class) {
    description = "직렬 전용 시험(태그 serial)"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("serial") }
    maxParallelForks = 1
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// When tests are picked with something like `test --tests X`, pass the same filter to slowTest and serialTest: X runs in whichever group holds it, and groups without a match are skipped silently.
for (t in listOf(tasks.test, slowTest, serialTest)) {
    t.configure { filter.isFailOnNoMatchingTests = false }
}
gradle.taskGraph.whenReady {
    val args = gradle.startParameter.taskNames
    val picked = args.indices.filter { args[it] == "--tests" && it + 1 < args.size }.map { args[it + 1] }
    if (picked.isNotEmpty() && args.indexOf("test") >= 0) {
        for (t in listOf(slowTest, serialTest)) {
            t.get().filter.setIncludePatterns(*picked.toTypedArray())
        }
    }
}

// Large-input, memory-ceiling tests: run with -Xmx256m. These two lines are the only place the heap sizes are defined (shared by heavyTest and heavyMarginTest).
// The margin test defaults to a 128m heap: the margin was once 12% because of the doubling buffer, and after the fix it still passed at 100m,
// so if the margin shrinks again this test fails even without extra load.
val heavyXmxValue = (findProperty("heavy.xmx") ?: "256m").toString()
val heavyMarginXmxValue = (findProperty("heavy.margin.xmx") ?: "128m").toString()

val heavyTest by tasks.registering(Test::class) {
    description = "큰 입력과 메모리 상한(-Xmx256m) 시험"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("heavy") }
    // to probe heap headroom: -Pheavy.xmx=200m (default 256m)
    maxHeapSize = heavyXmxValue
    jvmArgs("-Xmx$heavyXmxValue")
    maxParallelForks = testForks
    shouldRunAfter(tasks.test)
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    finalizedBy("heavyMarginTest")
}

// Heap margin tests (tag heavyMargin): rerun the heavy test that uses the heap most tightly, with a smaller heap (default 128m).
// Runs after heavyTest finishes. Change the heap with -Pheavy.margin.xmx=<value>.
val heavyMarginTest by tasks.registering(Test::class) {
    description = "힙 마진 시험(기본 -Xmx128m, 태그 heavyMargin)"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("heavyMargin") }
    maxHeapSize = heavyMarginXmxValue
    jvmArgs("-Xmx$heavyMarginXmxValue")
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Memory measurement (tag measure): excluded from the default test and heavyTest. Heap is set with -Pmeasure.xmx=2g (default); GC log with -Pmeasure.gclog=<file>.
val measureTest by tasks.registering(Test::class) {
    description = "큰 글 병합 메모리 측정(기본 -Xmx2g, 태그 measure)"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("measure") }
    val xmx = (findProperty("measure.xmx") ?: "2g").toString()
    maxHeapSize = xmx
    jvmArgs("-Xmx$xmx")
    (findProperty("measure.gclog") as String?)?.let { jvmArgs("-Xlog:gc:file=$it") }
    // any extra JVM options (for example JFR sampling, -XX:StartFlightRecording=filename=...): -Pmeasure.jvmargs="opt opt"
    (findProperty("measure.jvmargs") as String?)?.let { jvmArgs(it.split(" ").filter { a -> a.isNotEmpty() }) }
    shouldRunAfter(tasks.test)
    testLogging { events("failed", "skipped", "standard_out"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Kotlin usage check (V25): the compiler and stdlib come only from these dedicated configurations, so Kotlin never enters the product or test classpath.
val kotlinCompiler by configurations.creating
val kotlinCheckRuntime by configurations.creating
dependencies {
    kotlinCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.10")
    kotlinCompiler("org.jetbrains.kotlin:kotlin-reflect:2.4.10") // the 1.6.10 that the compiler pom asks for is not available
    kotlinCheckRuntime("org.jetbrains.kotlin:kotlin-stdlib:2.4.10")
}

val kotlinCheckClasses = layout.buildDirectory.dir("kotlin-check/classes")
val compileKotlinCheck by tasks.registering(JavaExec::class) {
    description = "docs/stubs-kotlin-check 와 src/kotlinCheck 의 Kotlin 사용 예시를 컴파일한다(경고도 오류)"
    group = "verification"
    dependsOn(tasks.classes)
    val sources = listOf("docs/stubs-kotlin-check", "src/kotlinCheck/kotlin")
    inputs.files(sources.map { fileTree(it) })
    inputs.files(sourceSets.main.get().output)
    outputs.dir(kotlinCheckClasses)
    classpath = kotlinCompiler
    mainClass = "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"
    jvmArgs("-Xmx768m")
    val cp = files(sourceSets.main.get().output, sourceSets.main.get().compileClasspath, sourceSets.main.get().runtimeClasspath, kotlinCheckRuntime)
    doFirst {
        args(
            "-no-stdlib", "-no-reflect", "-Werror", "-jvm-target", "21",
            "-d", kotlinCheckClasses.get().asFile.absolutePath,
            "-cp", cp.files.filter { it.exists() }.joinToString(File.pathSeparator)
        )
        args(sources.filter { file(it).exists() }.map { file(it).absolutePath })
    }
}

// KotlinUsageTest reads the Kotlin classes and stdlib through a separate class loader (Kotlin is not on the test classpath).
tasks.test {
    doFirst {
        systemProperty("hg4j.kotlin.classes", kotlinCheckClasses.get().asFile.absolutePath)
        systemProperty("hg4j.kotlin.stdlib", kotlinCheckRuntime.files.joinToString(File.pathSeparator))
    }
}

// Prepares build/casefold for the case-insensitive volume tests (scripts/casefold/run.sh): jar copies and a JVM argument file to use inside the container (BUILD.md).
val casefoldPrepare by tasks.registering {
    description = "컨테이너에서 시험을 돌릴 classpath 와 인자 파일을 만든다"
    group = "verification"
    dependsOn(tasks.testClasses, tasks.jar, "compileKotlinCheck")
    doLast {
        val out = layout.buildDirectory.dir("casefold").get().asFile
        val lib = File(out, "lib")
        lib.deleteRecursively()
        lib.mkdirs()
        // Copy both class directories and jars into build/casefold so that recompiling while the tests run cannot disturb them.
        val copied = HashMap<File, String>()
        fun local(f: File): String = copied.getOrPut(f) {
            val to = File(lib, "${copied.size}-${f.name}")
            f.copyRecursively(to, true)
            to.absolutePath
        }
        val cp = sourceSets.test.get().runtimeClasspath.files.filter { it.exists() }.map { local(it) }
        val deps = configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts
            .map { "${it.moduleVersion.id.group}:${it.moduleVersion.id.name}:${it.moduleVersion.id.version}" }.sorted().joinToString(",")
        val props = listOf(
            "hg4j.runtime.deps=$deps",
            "hg4j.notice.file=${layout.projectDirectory.file("NOTICE").asFile.absolutePath}",
            "hg4j.jar.file=${local(tasks.jar.get().archiveFile.get().asFile)}",
            "hg4j.vectors.dir=$vectorsDir",
            "hg4j.kotlin.classes=${local(kotlinCheckClasses.get().asFile)}",
            "hg4j.kotlin.stdlib=" + kotlinCheckRuntime.files.joinToString(File.pathSeparator) { local(it) },
            "hg4j.test.classes=${local(sourceSets.test.get().output.classesDirs.singleFile)}")
        File(out, "java.args").writeText((listOf("-cp", cp.joinToString(File.pathSeparator)) + props.map { "-D$it" })
            .joinToString("\n") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" } + "\n")
    }
}

// Publishing setup. The license is Apache 2.0 (LICENSE, NOTICE). Central cannot delete or amend a version once it is public, so follow these steps in order.
// 1. The version must not contain -SNAPSHOT (Central rejects SNAPSHOT uploads).
// 2. ./gradlew publishToMavenCentral only uploads and does not release (publishAndRelease is deliberately not used).
// 3. In the Central Portal, check the file lists of the uploaded jar, sources jar and javadoc jar and the POM by hand, then a person presses the release button.
mavenPublishing {
    coordinates("io.github.search5.hg4j", "hg4j", version.toString())
    publishToMavenCentral()
    // Central requires a sources jar and a javadoc jar. The sources jar contains only src/main/java (BUILD.md, "Distribution").
    configure(JavaLibrary(javadocJar = JavadocJar.Javadoc(), sourcesJar = true))
    // Sign only when a signing key is configured (publishToMavenLocal and POM generation still work without a key).
    if (providers.gradleProperty("signingInMemoryKey").isPresent || providers.gradleProperty("signing.keyId").isPresent) {
        signAllPublications()
    }
    pom {
        name = "hg4j"
        description = "Pure Java implementation of Mercurial (hg) version control system"
        url = "https://github.com/search5/hg4j"
        licenses {
            license {
                name = "The Apache License, Version 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
            }
        }
        developers {
            developer {
                id = "hg4j"
                name = "Andrew Lee"
            }
        }
        scm {
            connection = "scm:git:git://github.com/search5/hg4j.git"
            developerConnection = "scm:git:ssh://github.com/search5/hg4j.git"
            url = "https://github.com/search5/hg4j"
        }
    }
}
