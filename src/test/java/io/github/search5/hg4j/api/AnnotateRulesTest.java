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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.AnnotateOrigin;
import io.github.search5.hg4j.model.AnnotatedFile;
import io.github.search5.hg4j.model.AnnotatedLine;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * annotate rules (S11 section 14, AN-1 to AN-5, AN-9, AN-12, AN-15, AN-17 to AN-20) and the public contract: per-line values, following renames and copies, binary files, error kinds,
 * the command contract, limits, cancellation and deadlines, no writes, and visible ranges. The comparison against a real hg (origin decisions and merges) is in {@link AnnotateHgTest}.
 */
class AnnotateRulesTest {
    private static OpenOptions options(HgLimits limits) {
        HgEnvironment.Builder b = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"));
        if (limits != null) {
            b.limits(limits);
        }
        return OpenOptions.defaults().environment(b.build());
    }

    private static final HgUser A = new HgUser("Alice <a@x.org>");
    private static final HgUser B = new HgUser("홍길동 <h@x.org>");

    private static OffsetDateTime when(int day, int offsetHours) {
        return OffsetDateTime.of(2020, 1, day, 0, 0, 0, 0, ZoneOffset.ofHours(offsetHours));
    }

    private static NodeId commit(Hg hg, ParentSpec p, HgUser u, OffsetDateTime d, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(p).setUser(u).setMessage("m").setDate(d);
        for (FileChange ch : changes) {
            c.addChange(ch);
        }
        return c.call().node();
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private interface Body {
        void run(Hg hg, Path dir) throws Exception;
    }

    private static void with(HgLimits limits, Body body) throws Exception {
        Path work = SafeFiles.newTempDir("annotate");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(limits)).call()) {
            body.run(hg, work.resolve("r"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void linesCarryTheirOriginAndTheResultIsImmutable() throws Exception {
        with(null, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("f.txt", "one\ntwo\nthree\n"));
            NodeId r1 = commit(hg, new ParentSpec.Node(r0), B, when(2, 9), put("f.txt", "one\nTWO\nthree\nfour"));
            AnnotatedFile f = hg.annotate().setRevision(r1).setPath("f.txt").call();
            assertThat(f.path()).isEqualTo(RepoPath.of("f.txt"));
            assertThat(f.revision()).isEqualTo(r1);
            assertThat(f.isBinary()).isFalse();
            assertThat(f.lineCount()).isEqualTo(4);
            assertThat(new String(f.contents(), StandardCharsets.UTF_8)).isEqualTo("one\nTWO\nthree\nfour");
            assertThat(new String(f.lineBytes(3), StandardCharsets.UTF_8)).isEqualTo("four"); // a line without a trailing newline is returned as is (AN-4)
            assertThat(new String(f.lineBytes(0), StandardCharsets.UTF_8)).isEqualTo("one\n");
            assertThat(f.origin(0).node()).isEqualTo(r0);
            assertThat(f.origin(1).node()).isEqualTo(r1);
            assertThat(f.origin(2).node()).isEqualTo(r0);
            assertThat(f.origin(3).node()).isEqualTo(r1);
            assertThat(f.origin(0).rev()).isEqualTo(0);
            assertThat(f.origin(1).rev()).isEqualTo(1);
            assertThat(f.origin(0).author()).isEqualTo("Alice <a@x.org>");
            assertThat(f.origin(1).author()).isEqualTo("홍길동 <h@x.org>");
            assertThat(f.origin(1).date()).isEqualTo(when(2, 9));
            assertThat(f.origin(1).date().getOffset()).isEqualTo(ZoneOffset.ofHours(9));
            assertThat(f.origin(0).path()).isEqualTo(RepoPath.of("f.txt"));
            assertThat(f.originLine(1)).isEqualTo(2);
            assertThat(f.originLine(3)).isEqualTo(4);
            assertThat(f.origin(0)).isSameAs(f.origin(2)); // lines from the same changeset share one origin object
            List<AnnotatedLine> lines = f.lines();
            assertThat(lines).hasSize(4);
            assertThat(lines.get(1).index()).isEqualTo(1);
            assertThat(lines.get(1).origin()).isSameAs(f.origin(1));
            assertThat(lines.get(1).originLine()).isEqualTo(2);
            assertThat(new String(lines.get(1).content(), StandardCharsets.UTF_8)).isEqualTo("TWO\n");
            f.contents()[0] = 'X';
            f.lineBytes(0)[0] = 'X';
            assertThat(new String(f.lineBytes(0), StandardCharsets.UTF_8)).isEqualTo("one\n");
            assertThatThrownBy(() -> f.lineBytes(4)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> f.origin(-1)).isInstanceOf(IndexOutOfBoundsException.class);
            assertThatThrownBy(() -> f.originLine(4)).isInstanceOf(IndexOutOfBoundsException.class);
            // at revision 0 the result reflects the content up to that revision (AN-12)
            AnnotatedFile old = hg.annotate().setRevision(r0).setPath("f.txt").call();
            assertThat(old.lineCount()).isEqualTo(3);
            assertThat(old.origin(1).node()).isEqualTo(r0);
            // the result stays readable after use, even after the repository is closed
            hg.close();
            assertThat(f.origin(1).author()).isEqualTo("홍길동 <h@x.org>");
        });
    }

    @Test
    void renameAndCopyAreFollowedUnlessTurnedOff() throws Exception {
        with(null, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("f.txt", "one\ntwo\n"));
            NodeId r1 = commit(hg, new ParentSpec.Node(r0), B, when(2, 0),
                    new FileChange.Rename("f.txt", "g.txt", FileContent.of("one\ntwo\nfive\n".getBytes(StandardCharsets.UTF_8)), null));
            NodeId r2 = commit(hg, new ParentSpec.Node(r1), A, when(3, 0),
                    new FileChange.Copy("g.txt", "h.txt", FileContent.of("one\ntwo\nfive\nsix\n".getBytes(StandardCharsets.UTF_8)), null));
            AnnotatedFile g = hg.annotate().setRevision(r2).setPath("g.txt").call();
            assertThat(g.origin(0).node()).isEqualTo(r0);
            assertThat(g.origin(0).path()).isEqualTo(RepoPath.of("f.txt")); // the path before the rename (AN-9)
            assertThat(g.origin(2).node()).isEqualTo(r1);
            assertThat(g.origin(2).path()).isEqualTo(RepoPath.of("g.txt"));
            AnnotatedFile h = hg.annotate().setRevision(r2).setPath("h.txt").call();
            assertThat(h.origin(0).node()).isEqualTo(r0);
            assertThat(h.origin(0).path()).isEqualTo(RepoPath.of("f.txt"));
            assertThat(h.origin(2).node()).isEqualTo(r1);
            assertThat(h.origin(2).path()).isEqualTo(RepoPath.of("g.txt"));
            assertThat(h.origin(3).node()).isEqualTo(r2);
            assertThat(h.origin(3).path()).isEqualTo(RepoPath.of("h.txt"));
            AnnotatedFile h2 = hg.annotate().setRevision(r2).setPath("h.txt").setFollowCopies(false).call();
            for (int i = 0; i < 4; i++) {
                assertThat(h2.origin(i).node()).isEqualTo(r2);
                assertThat(h2.origin(i).path()).isEqualTo(RepoPath.of("h.txt"));
                assertThat(h2.originLine(i)).isEqualTo(i + 1);
            }
            // the new name does not exist at the revision before the rename (AN-3)
            assertThatThrownBy(() -> hg.annotate().setRevision(r0).setPath("g.txt").call()).isInstanceOfSatisfying(HgLookupException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
        });
    }

    @Test
    void binaryAndEmptyFiles() throws Exception {
        with(null, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("bin.dat", "a\0b\nc\n"), put("e.txt", ""));
            AnnotatedFile bin = hg.annotate().setRevision(r0).setPath("bin.dat").call();
            assertThat(bin.isBinary()).isTrue();
            assertThat(bin.lineCount()).isZero();
            AnnotatedFile text = hg.annotate().setRevision(r0).setPath("bin.dat").setTreatAsText(true).call();
            assertThat(text.isBinary()).isFalse();
            assertThat(text.lineCount()).isEqualTo(2);
            assertThat(text.origin(1).node()).isEqualTo(r0);
            AnnotatedFile empty = hg.annotate().setRevision(r0).setPath("e.txt").call();
            assertThat(empty.isBinary()).isFalse();
            assertThat(empty.lineCount()).isZero();
            assertThat(empty.lines()).isEmpty();
        });
    }

    @Test
    void errorKindsAndContract() throws Exception {
        with(null, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("d/x.txt", "x\n"), put("y.txt", "y\n"));
            NodeId r1 = commit(hg, new ParentSpec.Node(r0), A, when(2, 0), new FileChange.Delete(RepoPath.of("y.txt")));
            for (String p : List.of("nofile", "y.txt", "", ".", "..", "../x", "d/../d/x.txt", "/abs", "nul\0")) {
                assertThatThrownBy(() -> hg.annotate().setRevision(r1).setPath(p).call()).as(p)
                        .isInstanceOfSatisfying(HgLookupException.class, e -> {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN);
                            assertThat(e.getMessage()).doesNotContain(dir.toString());
                        });
            }
            assertThatThrownBy(() -> hg.annotate().setRevision(r1).setPath("d").call()).isInstanceOfSatisfying(HgLookupException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOT_A_FILE)); // D-27
            assertThatThrownBy(() -> hg.annotate().setRevision(new RevisionSelector.Any("99")).setPath("d/x.txt").call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            assertThatThrownBy(() -> hg.annotate().setRevision(new RevisionSelector.Any("null")).setPath("d/x.txt").call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            assertThat(hg.annotate().setRevision(new RevisionSelector.Any("tip")).setPath("d/x.txt").call().lineCount()).isEqualTo(1);
            // missing required input, and single execution
            assertThatThrownBy(() -> hg.annotate().setPath("y.txt").call()).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> hg.annotate().setRevision(r0).call()).isInstanceOf(IllegalArgumentException.class);
            AnnotateCommand once = hg.annotate().setRevision(r0).setPath("y.txt");
            once.call();
            assertThatThrownBy(once::call).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> once.setPath("d/x.txt")).isInstanceOf(IllegalStateException.class);
            // a command that failed for missing input can be completed and reused
            AnnotateCommand fill = hg.annotate().setRevision(r0);
            assertThatThrownBy(fill::call).isInstanceOf(IllegalArgumentException.class);
            assertThat(fill.setPath("y.txt").call().lineCount()).isEqualTo(1);
            // the original byte path
            assertThat(hg.annotate().setRevision(r0).setPath(RepoPath.of("y.txt")).call().lineCount()).isEqualTo(1);
        });
    }

    @Test
    void fileSizeAndLineLimitsAreResourceErrors() throws Exception {
        HgLimits tight = HgLimits.builder().annotateFileMaxBytes(20).annotateFileMaxLines(3).build();
        assertThat(HgLimits.builder().build().annotateFileMaxBytes()).isEqualTo(32L << 20);
        assertThat(HgLimits.builder().build().annotateFileMaxLines()).isEqualTo(1_250_000L);
        with(tight, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("ok.txt", "a\nb\nc\n"), put("long.txt", "aaaaaaaaaaaaaaaaaaaaaaaaa\n"),
                    put("many.txt", "1\n2\n3\n4\n"));
            assertThat(hg.annotate().setRevision(r0).setPath("ok.txt").call().lineCount()).isEqualTo(3);
            for (String p : List.of("long.txt", "many.txt")) {
                assertThatThrownBy(() -> hg.annotate().setRevision(r0).setPath(p).call()).as(p)
                        .isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            }
            // the same error when an earlier revision in the history exceeds the limit (that revision must be read to find the origin)
            NodeId r1 = commit(hg, new ParentSpec.Node(r0), A, when(2, 0), put("many.txt", "1\n2\n"));
            NodeId r2 = commit(hg, new ParentSpec.Node(r1), A, when(3, 0), put("many.txt", "1\n3\n"));
            assertThatThrownBy(() -> hg.annotate().setRevision(r2).setPath("many.txt").call())
                    .isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
            assertThatThrownBy(() -> hg.annotate().setRevision(r1).setPath("many.txt").call()).isInstanceOf(HgLimitException.class);
        });
    }

    @Test
    void deadlineAndCancellation() throws Exception {
        with(null, (hg, dir) -> {
            NodeId prev = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("f.txt", lines(200, 0)));
            for (int i = 1; i <= 60; i++) {
                prev = commit(hg, new ParentSpec.Node(prev), A, when(1, 0), put("f.txt", lines(200, i)));
            }
            NodeId tip = prev;
            assertThat(hg.annotate().setRevision(tip).setPath("f.txt").call().lineCount()).isEqualTo(200);
            AtomicInteger begins = new AtomicInteger();
            AtomicInteger ends = new AtomicInteger();
            HgProgressMonitor immediately = new HgProgressMonitor() {
                @Override
                public void beginTask(String title, long totalWork) {
                    begins.incrementAndGet();
                }

                @Override
                public void endTask() {
                    ends.incrementAndGet();
                }

                @Override
                public boolean isCancelled() {
                    return true;
                }
            };
            assertThatThrownBy(() -> hg.annotate().setRevision(tip).setPath("f.txt").setProgressMonitor(immediately).call())
                    .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(ends.get()).isEqualTo(begins.get());
            // cancellation while walking back through the history
            AtomicInteger polls = new AtomicInteger();
            HgProgressMonitor later = () -> polls.incrementAndGet() > 30;
            assertThatThrownBy(() -> hg.annotate().setRevision(tip).setPath("f.txt").setProgressMonitor(later).call())
                    .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            assertThat(polls.get()).isGreaterThan(30);
            assertThatThrownBy(() -> hg.annotate().setRevision(tip).setPath("f.txt").setTimeout(Duration.ofNanos(1)).call())
                    .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TIMEOUT));
            // thread interrupt
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> hg.annotate().setRevision(tip).setPath("f.txt").call())
                        .isInstanceOfSatisfying(HgCancelledException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            } finally {
                Thread.interrupted();
            }
            // the same handle remains usable after cancellation
            assertThat(hg.annotate().setRevision(tip).setPath("f.txt").call().lineCount()).isEqualTo(200);
        });
    }

    private static String lines(int n, int salt) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(i % 20 == salt % 20 ? "changed-" + salt : "line-" + i).append('\n');
        }
        return sb.toString();
    }

    @Test
    void annotateWritesNothingAndTakesNoLock() throws Exception {
        with(null, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("f.txt", "one\ntwo\n"));
            NodeId r1 = commit(hg, new ParentSpec.Node(r0), A, when(2, 0), put("f.txt", "one\nTWO\n"));
            String before = treeDigest(dir);
            hg.annotate().setRevision(r1).setPath("f.txt").call();
            assertThat(treeDigest(dir)).isEqualTo(before);
            assertThat(Files.exists(dir.resolve(".hg/store/lock")) || Files.exists(dir.resolve(".hg/wlock"))).isFalse();
        });
    }

    private static String treeDigest(Path root) throws IOException, java.security.NoSuchAlgorithmException {
        Map<String, String> m = new TreeMap<>();
        try (var s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String rel = root.relativize(p).toString();
                if (Files.isRegularFile(p)) {
                    m.put(rel, Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis() + ":"
                            + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(p))));
                } else {
                    m.put(rel, "dir");
                }
            }
        }
        return m.toString();
    }

    @Test
    void secretChangesetsAreUnknownInTheDefaultScope() throws Exception {
        with(null, (hg, dir) -> {
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("f.txt", "one\n"));
            NodeId secret = hg.commit().setParent(new ParentSpec.Node(r0)).setUser(A).setMessage("s").setDate(when(2, 0))
                    .setPhase(Phase.SECRET).addChange(put("f.txt", "one\nsecret\n")).call().node();
            assertThatThrownBy(() -> hg.annotate().setRevision(secret).setPath("f.txt").call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            AnnotatedFile f = hg.includingSecret().annotate().setRevision(secret).setPath("f.txt").call();
            assertThat(f.origin(1).node()).isEqualTo(secret);
            assertThat(f.origin(0).node()).isEqualTo(r0);
        });
    }

    @Test
    void originsOfManyLinesStayCompact() throws Exception {
        with(null, (hg, dir) -> {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 20_000; i++) {
                sb.append("line number ").append(i).append('\n');
            }
            NodeId r0 = commit(hg, new ParentSpec.Root(), A, when(1, 0), put("big.txt", sb.toString()));
            AnnotatedFile f = hg.annotate().setRevision(r0).setPath("big.txt").call();
            assertThat(f.lineCount()).isEqualTo(20_000);
            AnnotateOrigin first = f.origin(0);
            for (int i = 0; i < f.lineCount(); i++) {
                assertThat(f.origin(i)).isSameAs(first);
            }
            assertThat(f.originLine(19_999)).isEqualTo(20_000);
            List<Object> seen = new ArrayList<>();
            for (AnnotatedLine l : f.lines()) {
                seen.add(l.origin());
            }
            assertThat(seen).hasSize(20_000);
        });
    }
}
