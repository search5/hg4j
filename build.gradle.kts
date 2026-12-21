import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.JavaLibrary

plugins {
    `java-library`
    // Maven Central(Central Publisher Portal) 게시. Sonatype은 공식 Gradle 플러그인을 주지 않아 널리 쓰는 vanniktech 플러그인을 쓴다.
    // 네임스페이스(io.github.search5) 검증과 User Token 발급은 central.sonatype.com 에서 따로 하고, 토큰은 ~/.gradle/gradle.properties 의
    // mavenCentralUsername, mavenCentralPassword 로 둔다. 서명 키도 같은 파일에 둔다(저장소에 넣지 않는다).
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
    implementation("org.tukaani:xz:1.12") // archive 의 txz(S11 9.3: JDK 에 xz 압축기가 없다)

    testImplementation("jakarta.servlet:jakarta.servlet-api:6.1.0") // apiusage 클래스를 JUnit 이 훑을 때 필요
    // 실제 서블릿 컨테이너 위의 동작 시험(S06 후속). 시험 전용이며 제품 classpath 로 새지 않는다
    testImplementation("org.apache.tomcat.embed:tomcat-embed-core:11.0.25") { exclude(group = "org.apache.tomcat", module = "tomcat-annotations-api") }
    testImplementation("jakarta.annotation:jakarta.annotation-api:3.0.0") // tomcat-annotations-api 가 캐시에 없어 같은 API 를 이것으로
    testImplementation("org.eclipse.jetty:jetty-server:12.1.12")
    testImplementation("org.eclipse.jetty.ee11:jetty-ee11-servlet:12.1.12") {
        exclude(group = "org.eclipse.jetty", module = "jetty-jmx")
        exclude(group = "org.eclipse.jetty", module = "jetty-util-ajax")
    }
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("net.bytebuddy:byte-buddy:1.18.11") // assertj 가 요구하는 1.18.3 이 캐시에 없어 있는 버전으로 고정
    testImplementation("org.junit.platform:junit-platform-launcher") // 컴파일에도 쓴다(vectors.CasefoldLauncher)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

// 배포물에는 원본 식별자가 든 기록(docs/)과 정답 생성 스크립트(vectors/, 시험 소스)를 넣지 않는다.
// jar 는 main 산출물과 아래 META-INF 만 담는다. sources jar 나 게시 설정을 더할 때도 src/main 밖은 넣지 않는다(BUILD.md "배포물").
// 배포 산출물(jar; sources/javadoc jar 를 만들게 되면 그것도)에 LICENSE, NOTICE, 의존 라이선스 전문을 함께 싣는다
tasks.withType<Jar>().configureEach {
    metaInf {
        from(layout.projectDirectory.file("LICENSE"))
        from(layout.projectDirectory.file("NOTICE"))
        from(layout.projectDirectory.dir("licenses")) { into("licenses") }
    }
}

// 공개 API 문서: internal 은 문서 대상이 아니다. doclint 는 설계 골격 검사와 같게 -missing 만 뺀 전부(오류 0, 경고 0)
tasks.withType<Javadoc>().configureEach {
    (options as StandardJavadocDocletOptions).encoding = "UTF-8"
    exclude("**/internal/**")
    (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:all,-missing", "-quiet")
    (options as StandardJavadocDocletOptions).addBooleanOption("Werror", true)
    // 주의 사항 표시용 블록 태그(JDK 가 쓰는 것과 같은 이름): 호출자가 알아야 할 것, 구현상의 주의
    (options as StandardJavadocDocletOptions).tags("apiNote:a:API Note:", "implSpec:a:Implementation Requirements:", "implNote:a:Implementation Note:")
}

// 시험이 쓰는 임시 폴더와 정답 위치는 모두 이 프로젝트 안이다
val vectorsDir = layout.projectDirectory.dir("vectors").asFile.absolutePath
val testTmpDir = layout.buildDirectory.dir("tmp/test-vectors").get().asFile.absolutePath
// 시험 클래스 병렬 수(자원 방침상 최대 2). 직렬로 돌리려면 -Ptest.forks=1
val testForks = (findProperty("test.forks") ?: "2").toString().toInt().coerceIn(1, 2)
tasks.withType<Test>().configureEach {
    inputs.file(layout.projectDirectory.file("NOTICE")) // NOTICE 일치 시험이 읽는다: 바뀌면 다시 돈다
    inputs.file(layout.projectDirectory.file("LICENSE"))
    inputs.dir(layout.projectDirectory.dir("licenses"))
    // 죽은 자식 JVM 이 남긴 zstd-jni 네이티브 라이브러리 사본은 시험 앞뒤로 지운다
    val dropNativeCopies = Action<Task> { File(testTmpDir).listFiles { f -> f.name.startsWith("libzstd-jni-") }?.forEach { it.delete() } }
    doFirst(dropNativeCopies)
    doLast(dropNativeCopies)
    dependsOn(tasks.jar) // NoticeLicenseBundleTest 가 배포 jar 를 읽는다
    doFirst {
        File(testTmpDir).mkdirs()
        // NOTICE 일치 시험이 읽는다: 제품 runtimeClasspath 가 실제로 푼 모든 의존(전이 포함)의 "그룹:이름:판"
        systemProperty("hg4j.runtime.deps", configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts
            .map { "${it.moduleVersion.id.group}:${it.moduleVersion.id.name}:${it.moduleVersion.id.version}" }.sorted().joinToString(","))
        systemProperty("hg4j.notice.file", layout.projectDirectory.file("NOTICE").asFile.absolutePath)
        systemProperty("hg4j.jar.file", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    }
    systemProperty("hg4j.vectors.dir", vectorsDir)
    systemProperty("java.io.tmpdir", testTmpDir)
    environment("LC_ALL", "C.UTF-8") // 파일 이름을 UTF-8 로 해석한다(S01 의 비 ASCII 이름)
}

// 빠른 단위 시험: 큰 입력 시험(heavy 태그)은 제외
// 클래스 단위 병렬(JVM 둘). 직렬 전용 태그(serial)는 serialTest 가 따로 돌린다(이유 목록은 BUILD.md)
tasks.test {
    useJUnitPlatform { excludeTags("heavy", "measure", "serial", "slow") }
    dependsOn("compileKotlinCheck") // Kotlin 사용 시험(KotlinUsageTest)이 컴파일된 클래스를 읽는다
    maxParallelForks = testForks
    finalizedBy("slowTest", "serialTest")
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// 정답 재생이 몇 분씩 걸리는 클래스(태그 slow). Gradle 의 maxParallelForks 는 클래스를 순서대로 번갈아(라운드 로빈) 두 JVM 에 나눠 주므로
// 큰 클래스가 한쪽에 몰리면 한 JVM 이 혼자 끝까지 돈다(실측: 6개가 거의 직렬). 그래서 이 묶음은 JVM 하나에서 JUnit 이 클래스를 남는 쪽에
// 동적으로 넘기게(병렬 2) 한다. 이 클래스들은 각자 임시 폴더, 임시 포트, 별도 hg 프로세스만 쓴다(BUILD.md 의 점검 목록)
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
        // 큰 것부터 시작해야 끝이 맞는다(@Order 1=S14, 2=S08Remote, 3=S07, ...)
        systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\$OrderAnnotation")
    }
    mustRunAfter(tasks.test)
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// 직렬 전용 시험(태그 serial): 시간을 재거나 외부 데몬을 띄워 다른 시험과 겹치지 않게 한 JVM 으로 돌린다
val serialTest by tasks.registering(Test::class) {
    description = "직렬 전용 시험(태그 serial)"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("serial") }
    maxParallelForks = 1
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// `test --tests X` 처럼 시험을 고르면 같은 고르기를 slowTest 와 serialTest 에도 주어, X 가 어느 묶음에 있든 돌고 없는 묶음은 조용히 넘어간다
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

// 큰 입력, 메모리 상한 시험: JVM -Xmx256m. 힙 값은 이 두 줄이 유일한 곳이다(heavyTest 와 heavyMarginTest 가 함께 쓴다).
// 마진 시험의 힙은 기본 128m: 두 배 증가 버퍼 때문에 마진이 12% 였다가 고친 뒤 100m 에서도 통과했으므로,
// 마진이 다시 줄면 부하 없이도 이 시험이 실패한다.
val heavyXmxValue = (findProperty("heavy.xmx") ?: "256m").toString()
val heavyMarginXmxValue = (findProperty("heavy.margin.xmx") ?: "128m").toString()

val heavyTest by tasks.registering(Test::class) {
    description = "큰 입력과 메모리 상한(-Xmx256m) 시험"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("heavy") }
    // 힙 여유 확인용: -Pheavy.xmx=200m (기본 256m)
    maxHeapSize = heavyXmxValue
    jvmArgs("-Xmx$heavyXmxValue")
    maxParallelForks = testForks
    shouldRunAfter(tasks.test)
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    finalizedBy("heavyMarginTest")
}

// 힙 마진 시험(태그 heavyMargin): heavy 시험 가운데 힙을 가장 바짝 쓰는 것을 더 작은 힙(기본 128m)에서 다시 돈다.
// heavyTest 가 끝나면 이어서 돈다. 값은 -Pheavy.margin.xmx=<값> 으로 바꾼다.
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

// 메모리 측정(태그 measure): 기본 test 와 heavyTest 에서 빠진다. 힙은 -Pmeasure.xmx=2g(기본), GC 기록은 -Pmeasure.gclog=<파일>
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
    // 임의 JVM 옵션(예: JFR 표본 기록 -XX:StartFlightRecording=filename=...): -Pmeasure.jvmargs="옵션 옵션"
    (findProperty("measure.jvmargs") as String?)?.let { jvmArgs(it.split(" ").filter { a -> a.isNotEmpty() }) }
    shouldRunAfter(tasks.test)
    testLogging { events("failed", "skipped", "standard_out"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Kotlin 사용 시험(V25): 제품 classpath 와 test classpath 에 Kotlin 이 들어가지 않게 별도 구성에서만 컴파일러와 stdlib 를 받는다
val kotlinCompiler by configurations.creating
val kotlinCheckRuntime by configurations.creating
dependencies {
    kotlinCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.10")
    kotlinCompiler("org.jetbrains.kotlin:kotlin-reflect:2.4.10") // 컴파일러 pom 이 요구하는 1.6.10 은 캐시에 없다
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

// KotlinUsageTest 가 별도 클래스 로더로 Kotlin 클래스와 stdlib 를 읽는다(test classpath 에는 Kotlin 이 없다)
tasks.test {
    doFirst {
        systemProperty("hg4j.kotlin.classes", kotlinCheckClasses.get().asFile.absolutePath)
        systemProperty("hg4j.kotlin.stdlib", kotlinCheckRuntime.files.joinToString(File.pathSeparator))
    }
}

// 대소문자 무시 볼륨 시험(scripts/casefold/run.sh)이 컨테이너에서 쓸 jar 사본과 JVM 인자 파일을 build/casefold 에 만든다(BUILD.md)
val casefoldPrepare by tasks.registering {
    description = "컨테이너에서 시험을 돌릴 classpath 와 인자 파일을 만든다"
    group = "verification"
    dependsOn(tasks.testClasses, tasks.jar, "compileKotlinCheck")
    doLast {
        val out = layout.buildDirectory.dir("casefold").get().asFile
        val lib = File(out, "lib")
        lib.deleteRecursively()
        lib.mkdirs()
        // 시험이 도는 동안 다시 컴파일해도 흔들리지 않게 클래스 폴더와 jar 를 모두 build/casefold 로 베낀다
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

// 게시 설정. 라이선스는 Apache 2.0 이다(LICENSE, NOTICE). Central 은 한 번 공개한 버전을 지우거나 고칠 수 없으므로 아래 순서를 지킨다.
//  1. version 에 -SNAPSHOT 이 없어야 한다(SNAPSHOT 은 Central 에 올릴 수 없다).
//  2. ./gradlew publishToMavenCentral 은 올리기만 하고 공개하지 않는다(일부러 publishAndRelease 를 쓰지 않는다).
//  3. Central Portal 에서 올라간 jar, sources jar, javadoc jar 의 파일 목록과 POM 을 직접 확인한 뒤 사람이 공개 단추를 누른다.
mavenPublishing {
    coordinates("io.github.search5.hg4j", "hg4j", version.toString())
    publishToMavenCentral()
    // Central 은 sources jar 와 javadoc jar 를 요구한다. sources jar 는 src/main/java 만 담는다(BUILD.md "배포물").
    configure(JavaLibrary(javadocJar = JavadocJar.Javadoc(), sourcesJar = true))
    // 서명 키가 설정된 환경에서만 서명한다(키 없이도 publishToMavenLocal 과 pom 생성은 되게 한다).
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
