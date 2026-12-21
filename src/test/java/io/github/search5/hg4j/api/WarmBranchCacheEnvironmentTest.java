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
 * S01 BC-13: real failures in the cache-write environment. The write runs in a separate JVM whose view of the file system is altered.
 * It uses user isolation that works without root (bubblewrap: filling a small tmpfs, a read-only bind mount); the file size limit test
 * ({@code ulimit -f 0}, writes fail with {@code EFBIG}) always runs, with or without bubblewrap. It also covers a share repository
 * (the lock belongs to the source store, the cache to the share side).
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

    /** Warms in a separate JVM: one line {@code OK <state>} or {@code ERR <exception kind> <kind>}. */
    public static void main(String[] args) throws Exception {
        try (Hg hg = Hg.open(Path.of(args[0]), options(Duration.ZERO))) {
            if (args.length > 1 && args[1].equals("commit")) {
                // the automatic refresh on the write path swallows a failure to write the cache (BC-7): the commit must succeed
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

    /** Pre-extracts the zstd-jni native library into the test folder (so that the child JVM need not extract it into the temp folder). */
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
        // output is received through a pipe (under the file size limit even an output file cannot be written)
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
        // warm on a completely filled tmpfs (ending with No space is the normal outcome of filling it)
        cmd.addAll(List.of("sh", "-c", "dd if=/dev/zero of='" + cacheDir + "/filler' bs=1k count=1000 2>/dev/null; exec " + quote(javaCommand(repo))));
        assertThat(run(cmd, root)).isEqualTo("ERR HgRepositoryException IO");
        assertThat(cache(repo)).doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
        assertThat(repo.resolve(".hg/wlock")).doesNotExist();
        // outside the isolation the same repository is used normally
        assertThat(run(javaCommand(repo), root)).isEqualTo("OK CREATED");
    }

    /** The automatic refresh on the write path does not fail the commit when the cache cannot be written (BC-7): even with a full cache folder the commit succeeds and the repository stays intact. */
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

    /** Even when the temp folder is unusable and the native compression library cannot be extracted, it is reported as a repository error rather than an {@code Error} (the same as a temp folder on a full disk). */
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
        // the whole repository is read-only: even the lock file cannot be created. In every case a write failure is never reported as success and no file is left behind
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
        // the lock is the source's store lock: while the source's store lock is held, warming the share waits (LOCKED, or TIMEOUT at the deadline)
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
        // once released, the cache is created in the share's own .hg/cache (not the source's), and every lock is released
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
