/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 BC-13: 캐시 쓰기 환경의 실제 실패. 쓰기를 별도 JVM 에서 하고, 그 JVM 의 파일 시스템 보기를 바꾼다. root 없이 되는 사용자 격리
 * (bubblewrap: 작은 tmpfs 를 가득 채움, 읽기 전용 bind mount)을 쓰고, 파일 크기 제한({@code ulimit -f 0}, 쓰기가 {@code EFBIG})
 * 시험은 bubblewrap 과 상관없이 항상 돈다. 그리고 share 저장소(잠금은 원본 store 의 것, 캐시는 share 쪽)를 본다.
 */
class WarmBranchCacheEnvironmentTest {
    private Path root;
    private Path repo;
    private int seq;

    private static OpenOptions options(Duration lockTimeout) {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(HgLimits.builder().lockTimeout(lockTimeout).build()).build());
    }

    private static void grow(Path repo, int seq, int size) throws Exception {
        try (Hg hg = Hg.open(repo, options(Duration.ZERO))) {
            ParentSpec parent = seq == 1 ? new ParentSpec.Root() : new ParentSpec.Node(hg.tip().call());
            hg.commit().setParent(parent).setUser(new HgUser("t <t@example.org>")).setMessage("x".repeat(size))
                    .addChange(new FileChange.Put("f" + seq, FileContent.of(new byte[] {(byte) seq}), null)).call();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("warmenv");
        repo = root.resolve("r");
        Hg.init().setDirectory(repo).setOptions(options(Duration.ZERO)).call().close();
        grow(repo, ++seq, 300_000);
        Files.delete(cache(repo));
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private static Path cache(Path r) {
        return r.resolve(".hg/cache/" + BranchCache.FILE_NAME);
    }

    private static List<String> names(Path dir) throws Exception {
        try (Stream<Path> s = Files.list(dir)) {
            List<String> out = new ArrayList<>();
            s.forEach(p -> out.add(p.getFileName().toString()));
            out.sort(null);
            return out;
        }
    }

    /** 별도 JVM 에서 가열한다: 한 줄 {@code OK <state>} 또는 {@code ERR <예외 종류> <kind>}. */
    public static void main(String[] args) throws Exception {
        try (Hg hg = Hg.open(Path.of(args[0]), options(Duration.ZERO))) {
            if (args.length > 1 && args[1].equals("commit")) {
                // 쓰기 경로의 자동 갱신은 캐시를 쓰지 못해도 삼킨다(BC-7): 커밋은 성공해야 한다
                hg.commit().setParent(new ParentSpec.Node(hg.tip().call())).setUser(new HgUser("t <t@example.org>")).setMessage("later")
                        .addChange(new FileChange.Put("later", FileContent.of(new byte[] {7}), null)).call();
                System.out.println("OK COMMITTED");
                return;
            }
            System.out.println("OK " + hg.warmBranchCache().call().state());
        } catch (HgException e) {
            System.out.println("ERR " + e.getClass().getSimpleName() + " " + e.kind());
        }
    }

    private static List<String> javaCommand(Path r, String... jvmArgs) {
        return javaCommandWith(r, null, jvmArgs);
    }

    private static List<String> javaCommandWith(Path r, String mode, String... jvmArgs) {
        List<String> c = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx128m",
                "-XX:-UsePerfData"));
        c.addAll(List.of(jvmArgs));
        c.addAll(List.of("-cp", System.getProperty("java.class.path"), WarmBranchCacheEnvironmentTest.class.getName(), r.toString()));
        if (mode != null) {
            c.add(mode);
        }
        return c;
    }

    /** zstd-jni 의 네이티브 라이브러리를 시험 폴더에 미리 풀어 둔다(자식 JVM 이 임시 폴더에 풀지 않아도 되게). */
    private Path nativeLib() throws Exception {
        java.security.CodeSource cs = com.github.luben.zstd.Zstd.class.getProtectionDomain().getCodeSource();
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(Path.of(cs.getLocation().toURI()).toFile())) {
            String arch = System.getProperty("os.arch");
            var e = z.stream().filter(x -> x.getName().startsWith("linux/" + arch + "/") && x.getName().endsWith(".so")).findFirst()
                    .orElseThrow();
            Path out = root.resolve("libzstd-jni.so");
            try (var in = z.getInputStream(e)) {
                Files.copy(in, out);
            }
            return out;
        }
    }

    private static String quote(List<String> cmd) {
        StringBuilder b = new StringBuilder();
        for (String c : cmd) {
            b.append('\'').append(c.replace("'", "'\\''")).append("' ");
        }
        return b.toString();
    }

    private static String run(List<String> cmd, Path work) throws Exception {
        // 출력은 파이프로 받는다(파일 크기 제한 아래에서는 출력 파일도 쓸 수 없다)
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out;
        try (var in = p.getInputStream()) {
            out = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        boolean done = p.waitFor(2, TimeUnit.MINUTES);
        p.destroyForcibly();
        assertThat(done).as(out).isTrue();
        return out.lines().filter(l -> l.startsWith("OK ") || l.startsWith("ERR ")).findFirst().orElse("NO RESULT: " + out);
    }

    private static boolean bwrapWorks() {
        try {
            Process p = new ProcessBuilder("bwrap", "--bind", "/", "/", "--dev", "/dev", "--proc", "/proc", "true")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> bwrap(String... mounts) {
        List<String> c = new ArrayList<>(List.of("bwrap", "--bind", "/", "/", "--dev", "/dev", "--proc", "/proc"));
        c.addAll(List.of(mounts));
        return c;
    }

    @Test
    void aFullDiskIsAnIoErrorAndLeavesNoFiles() throws Exception {
        assumeTrue(bwrapWorks(), "bubblewrap 사용자 격리가 안 되는 환경: 아래의 파일 크기 제한 시험이 대신한다");
        Path cacheDir = repo.resolve(".hg/cache");
        List<String> cmd = bwrap("--size", "65536", "--tmpfs", cacheDir.toString());
        // 가득 채운 tmpfs 위에서 가열한다(채우기는 No space 로 끝나는 것이 정상)
        cmd.addAll(List.of("sh", "-c", "dd if=/dev/zero of='" + cacheDir + "/filler' bs=1k count=1000 2>/dev/null; exec " + quote(javaCommand(repo))));
        assertThat(run(cmd, root)).isEqualTo("ERR HgRepositoryException IO");
        assertThat(cache(repo)).doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
        assertThat(repo.resolve(".hg/wlock")).doesNotExist();
        // 격리 밖에서는 같은 저장소가 정상으로 쓰인다
        assertThat(run(javaCommand(repo), root)).isEqualTo("OK CREATED");
    }

    /** 쓰기 경로의 자동 갱신은 캐시를 쓰지 못해도 커밋을 실패시키지 않는다(BC-7): 가득 찬 캐시 폴더에서도 커밋되고 저장소가 온전하다. */
    @Test
    void aCommitSucceedsEvenWhenTheCacheCannotBeWritten() throws Exception {
        assumeTrue(bwrapWorks() && TestHg.available(), "bubblewrap 사용자 격리가 안 되는 환경");
        Path cacheDir = repo.resolve(".hg/cache");
        List<String> cmd = bwrap("--size", "65536", "--tmpfs", cacheDir.toString());
        cmd.addAll(List.of("sh", "-c", "dd if=/dev/zero of='" + cacheDir + "/filler' bs=1k count=1000 2>/dev/null; exec "
                + quote(javaCommandWith(repo, "commit"))));
        assertThat(run(cmd, root)).isEqualTo("OK COMMITTED");
        assertThat(TestHg.run(repo, "verify", "-q").rc()).as("저장소가 온전하다").isZero();
        assertThat(TestHg.run(repo, "log", "-r", "tip", "-T", "{desc}").out()).isEqualTo("later");
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
    }

    @Test
    void aFileSizeLimitIsAnIoErrorAndLeavesNoFiles() throws Exception {
        List<String> before = names(repo.resolve(".hg/cache"));
        List<String> cmd = List.of("sh", "-c", "ulimit -f 0; exec " + quote(javaCommand(repo, "-DZstdNativePath=" + nativeLib())));
        assertThat(run(cmd, root)).isEqualTo("ERR HgRepositoryException IO");
        assertThat(cache(repo)).doesNotExist();
        assertThat(names(repo.resolve(".hg/cache"))).as("임시 파일이 남지 않는다").isEqualTo(before);
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
        assertThat(run(javaCommand(repo), root)).isEqualTo("OK CREATED");
    }

    /** 임시 폴더를 쓸 수 없어 네이티브 압축 라이브러리를 풀지 못해도 {@code Error} 가 아니라 저장소 오류로 알린다(디스크가 가득 찬 임시 폴더와 같다). */
    @Test
    void anUnusableTempDirectoryForTheNativeLibraryIsAnIoErrorNotAnError() throws Exception {
        String r = run(javaCommand(repo, "-Djava.io.tmpdir=" + root.resolve("no-such-dir")), root);
        assertThat(r).isEqualTo("ERR HgRepositoryException IO");
        assertThat(cache(repo)).doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
    }

    @Test
    void aReadOnlyCacheDirectoryIsAnIoError() throws Exception {
        assumeTrue(bwrapWorks(), "bubblewrap 사용자 격리가 안 되는 환경: chmod 시험(WarmBranchCacheTest)이 대신한다");
        Path cacheDir = repo.resolve(".hg/cache");
        List<String> before = names(cacheDir);
        List<String> cmd = bwrap("--ro-bind", cacheDir.toString(), cacheDir.toString());
        cmd.addAll(javaCommand(repo));
        assertThat(run(cmd, root)).isEqualTo("ERR HgRepositoryException IO");
        assertThat(names(cacheDir)).isEqualTo(before);
    }

    @Test
    void aReadOnlyFileSystemIsReportedAndNothingChanges() throws Exception {
        assumeTrue(bwrapWorks(), "bubblewrap 사용자 격리가 안 되는 환경");
        // 저장소 전체가 읽기 전용: 잠금 파일부터 만들 수 없다. 어떤 경우에도 쓰기 실패를 성공으로 알리거나 파일을 남기지 않는다
        List<String> before = names(repo.resolve(".hg/cache"));
        List<String> cmd = bwrap("--ro-bind", repo.toString(), repo.toString());
        cmd.addAll(javaCommand(repo));
        String r = run(cmd, root);
        assertThat(r).startsWith("ERR HgRepositoryException ");
        assertThat(r).as("읽기 전용은 잠금이 아니라 IO 로 알린다").isEqualTo("ERR HgRepositoryException IO");
        assertThat(names(repo.resolve(".hg/cache"))).isEqualTo(before);
        assertThat(cache(repo)).doesNotExist();
    }

    @Test
    void aShareUsesTheSourceStoreLockAndItsOwnCache() throws Exception {
        assumeTrue(TestHg.available());
        Path share = root.resolve("share");
        assertThat(TestHg.run(root, "--config", "extensions.share=", "share", repo.toString(), share.toString()).rc()).isZero();
        assertThat(cache(share)).doesNotExist();
        // 잠금은 원본의 store 잠금이다: 원본의 store 잠금을 쥐면 share 의 가열이 기다린다(LOCKED, 마감이면 TIMEOUT)
        Path sourceLock = repo.resolve(".hg/store/lock");
        Files.createSymbolicLink(sourceLock, Path.of("otherhost:1"));
        try (Hg hg = Hg.open(share, options(Duration.ZERO))) {
            assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> hg.warmBranchCache().call()))
                    .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LOCKED));
        }
        try (Hg hg = Hg.open(share, options(Duration.ofSeconds(60)))) {
            long t0 = System.nanoTime();
            assertThat(org.assertj.core.api.Assertions.catchThrowable(
                    () -> hg.warmBranchCache().setTimeout(Duration.ofMillis(300)).call()))
                    .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(20));
        }
        assertThat(cache(share)).doesNotExist();
        assertThat(cache(repo)).doesNotExist();
        Files.delete(sourceLock);
        // 풀리면 캐시는 share 쪽 .hg/cache 에 만들어지고(원본의 것이 아니다), 잠금은 모두 풀린다
        try (Hg hg = Hg.open(share, options(Duration.ZERO))) {
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(io.github.search5.hg4j.model.BranchCacheWarmResult.State.CREATED);
            assertThat(hg.warmBranchCache().call().state()).isEqualTo(io.github.search5.hg4j.model.BranchCacheWarmResult.State.UNCHANGED);
        }
        assertThat(cache(share)).exists();
        assertThat(cache(repo)).as("원본의 캐시는 원본 쪽 가열이 만든다").doesNotExist();
        assertThat(Files.exists(sourceLock, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(share.resolve(".hg/wlock")).doesNotExist();
        assertThat(repo.resolve(".hg/wlock")).doesNotExist();
    }
}
