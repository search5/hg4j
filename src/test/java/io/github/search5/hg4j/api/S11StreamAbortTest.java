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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 M-7 (aborted streaming paths and slow consumers): when the caller's OutputStream throws, the query ends with that exception and leaves no
 * file handle, temporary file or compression thread behind. Queries take no write lock, so a slow download does not block writes. A rollback
 * during a download either ends with the content of the changeset that was started or fails; mixed content never ends as a success.
 */
@Tag("serial")
class S11StreamAbortTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final int SIZE = 6 << 20;

    private Path root;
    private Path repo;
    private NodeId base;
    private byte[] big;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().build());
    }

    private static byte[] text(String tag) {
        StringBuilder sb = new StringBuilder(SIZE + 100);
        int i = 0;
        while (sb.length() < SIZE) {
            sb.append(tag).append(' ').append(i++).append(" some filler text for the line\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private NodeId commit(Hg hg, NodeId parent, String path, byte[] content, Phase phase) throws Exception {
        return hg.commit().setUser(USER).setMessage("m " + path).setDate(WHEN).setPhase(phase)
                .setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent))
                .addChange(new FileChange.Put(path, FileContent.of(content), null)).call().node();
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("m7");
        repo = root.resolve("r");
        big = text("a");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            base = commit(hg, null, "big.txt", big, Phase.PUBLIC);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private static final class Boom extends IOException {
        private static final long serialVersionUID = 1L;

        Boom() {
            super("sink gone");
        }
    }

    /** A stream that throws once more than {@code limit} bytes have been written to it. */
    private static OutputStream failingAfter(long limit) {
        return new OutputStream() {
            private long n;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                n += len;
                if (n > limit) {
                    throw new Boom();
                }
            }
        };
    }

    private Set<String> files() throws IOException {
        try (Stream<Path> s = Files.walk(repo)) {
            Set<String> out = new TreeSet<>();
            s.filter(p -> !Files.isDirectory(p)).forEach(p -> out.add(repo.relativize(p).toString()));
            return out;
        }
    }

    private static Set<String> threads() {
        Set<String> out = new TreeSet<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive()) {
                out.add(t.getName() + "#" + t.threadId());
            }
        }
        return out;
    }

    /** Waits for threads started by the operation to disappear (for example compression threads) and returns the ones that remain. */
    private static Set<String> leftoverThreads(Set<String> before) throws InterruptedException {
        Set<String> extra = new TreeSet<>();
        for (int i = 0; i < 50; i++) {
            extra = threads();
            extra.removeAll(before);
            extra.removeIf(n -> n.startsWith("ForkJoinPool") || n.startsWith("Common-Cleaner") || n.startsWith("Reference Handler"));
            if (extra.isEmpty()) {
                return extra;
            }
            Thread.sleep(100);
        }
        return extra;
    }

    @Test
    void catToAFailingSinkEndsWithThatErrorAndLeavesNothingBehind() throws Exception {
        Set<String> filesBefore = files();
        try (Hg hg = Hg.open(repo, options())) {
            Set<String> threadsBefore = threads();
            assertThatThrownBy(() -> hg.cat().setRevision(base).setPath("big.txt").copyTo(failingAfter(1 << 20)))
                    .isInstanceOf(HgRepositoryException.class).hasRootCauseInstanceOf(Boom.class)
                    .satisfies(e -> assertThat(((HgRepositoryException) e).kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.IO));
            assertThat(leftoverThreads(threadsBefore)).isEmpty();
            // the repository is still usable
            assertThat(hg.cat().setRevision(base).setPath("big.txt").size()).isEqualTo(big.length);
        }
        assertThat(files()).isEqualTo(filesBefore);
    }

    @Test
    void everyArchiveFormatToAFailingSinkEndsWithThatErrorAndLeavesNothingBehind() throws Exception {
        Set<String> filesBefore = files();
        Set<String> tmpBefore = tmpEntries();
        try (Hg hg = Hg.open(repo, options())) {
            Set<String> threadsBefore = threads();
            for (ArchiveFormat f : new ArchiveFormat[] {ArchiveFormat.TAR, ArchiveFormat.TGZ, ArchiveFormat.TXZ, ArchiveFormat.ZIP}) {
                assertThatThrownBy(() -> hg.archive().setRevision(base).setFormat(f).setOutput(failingAfter(64 << 10)).call())
                        .as(f.name()).isInstanceOf(HgRepositoryException.class).hasRootCauseInstanceOf(Boom.class);
            }
            assertThat(leftoverThreads(threadsBefore)).isEmpty();
        }
        assertThat(files()).isEqualTo(filesBefore);
        assertThat(tmpEntries()).as("임시 폴더에 남은 것").isEqualTo(tmpBefore);
    }

    private static Set<String> tmpEntries() throws IOException {
        Set<String> out = new TreeSet<>();
        try (Stream<Path> s = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            s.map(p -> p.getFileName().toString()).filter(n -> n.contains("hg4j")).forEach(out::add);
        }
        return out;
    }

    @Test
    void diffTextToAFailingSinkEndsWithThatError() throws Exception {
        NodeId second;
        try (Hg hg = Hg.open(repo, options())) {
            second = commit(hg, base, "big.txt", text("b"), Phase.DRAFT);
            Set<String> threadsBefore = threads();
            assertThatThrownBy(() -> hg.diff().setFrom(base).setTo(second).copyTo(failingAfter(1 << 20)))
                    .isInstanceOf(HgRepositoryException.class).hasRootCauseInstanceOf(Boom.class);
            assertThat(leftoverThreads(threadsBefore)).isEmpty();
        }
    }

    @Test
    void aSlowDownloadDoesNotBlockWrites() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OutputStream slow = new OutputStream() {
            private boolean first = true;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (first) {
                    first = false;
                    inside.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
            }
        };
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (Hg reader = Hg.open(repo, options()); Hg writer = Hg.open(repo, options())) {
            Future<Long> download = ex.submit(() -> reader.cat().setRevision(base).setPath("big.txt").copyTo(slow));
            assertThat(inside.await(30, TimeUnit.SECONDS)).isTrue();
            // while the download is in progress with its consumer stalled, a write still acquires the lock and completes
            ExecutorService w = Executors.newSingleThreadExecutor();
            try {
                Future<NodeId> write = w.submit(() -> commit(writer, base, "other.txt", new byte[] {'x', '\n'}, Phase.DRAFT));
                assertThat(write.get(30, TimeUnit.SECONDS)).isNotNull();
            } finally {
                release.countDown();
                w.shutdownNow();
            }
            assertThat(download.get(60, TimeUnit.SECONDS)).isEqualTo(big.length);
        } finally {
            release.countDown();
            ex.shutdownNow();
        }
    }

    @Test
    void aRollbackDuringADownloadEndsWithTheStartedContentOrAnError() throws Exception {
        byte[] secondBytes = text("b");
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        OutputStream slow = new OutputStream() {
            private boolean first = true;

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                got.write(b, off, len);
                if (first) {
                    first = false;
                    inside.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
            }
        };
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try (Hg reader = Hg.open(repo, options()); Hg writer = Hg.open(repo, options())) {
            NodeId second = commit(writer, base, "big.txt", secondBytes, Phase.DRAFT);
            Future<Long> download = ex.submit(() -> reader.cat().setRevision(second).setPath("big.txt").copyTo(slow));
            assertThat(inside.await(30, TimeUnit.SECONDS)).isTrue();
            writer.rollback().call(); // the changeset being read disappears
            release.countDown();
            boolean ok;
            try {
                download.get(60, TimeUnit.SECONDS);
                ok = true;
            } catch (java.util.concurrent.ExecutionException e) {
                ok = false; // ending with an error is allowed
            }
            if (ok) {
                assertThat(MessageDigest.isEqual(MessageDigest.getInstance("SHA-1").digest(got.toByteArray()),
                        MessageDigest.getInstance("SHA-1").digest(secondBytes))).as("성공이면 시작한 changeset 의 내용 그대로").isTrue();
            }
        } finally {
            release.countDown();
            ex.shutdownNow();
        }
    }
}
