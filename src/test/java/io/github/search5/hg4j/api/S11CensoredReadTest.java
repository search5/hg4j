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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.ArchiveReader;
import vectors.SafeFiles;

/**
 * S11 C-4 (read hardening item 27): querying a censored file revision. The repository is made with real hg's censor extension (x of
 * revision 1 is censored). Observed with real hg 7.2: under the default policy (abort; warn behaves the same), any operation that has
 * to read the censored revision (cat, diff on either side, archive, log --patch, annotate) fails with {@code abort: censored node},
 * while operations that do not read it (manifest, files, status, path history in log, cat of another revision) are unaffected. With
 * {@code censor.policy=ignore} the content of the censored revision is empty (cat prints nothing, diff compares against an empty
 * side, archive produces an empty file).
 */
class S11CensoredReadTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static String[] fixture(Path dir, String hgrc) throws Exception {
        Files.createDirectories(dir);
        hg(dir, "init", ".");
        Files.writeString(dir.resolve("x"), "secret1\n");
        Files.writeString(dir.resolve("y"), "keep\n");
        hg(dir, "add", "x", "y");
        hg(dir, "commit", "-m", "c0", "-u", "t", "-d", "0 0");
        Files.writeString(dir.resolve("x"), "secret2\n");
        hg(dir, "commit", "-m", "c1", "-u", "t", "-d", "0 0");
        Files.writeString(dir.resolve("x"), "three\n");
        hg(dir, "commit", "-m", "c2", "-u", "t", "-d", "0 0");
        hg(dir, "--config", "extensions.censor=", "censor", "-r", "1", "-t", "removed", "x");
        if (hgrc != null) {
            Files.writeString(dir.resolve(".hg/hgrc"), hgrc);
        }
        return new String[] {hg(dir, "log", "-r", "0", "-T", "{node}"), hg(dir, "log", "-r", "1", "-T", "{node}"), hg(dir, "log", "-r", "2", "-T", "{node}")};
    }

    private static void expectCensored(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).satisfiesAnyOf(
                t -> assertThat(t).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CENSORED)),
                t -> assertThat(t).isInstanceOfSatisfying(HgCursorException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CENSORED)));
    }

    private static String diffText(Hg h, NodeId from, NodeId to) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (var s = h.diff().setFrom(from).setTo(to).call()) {
            for (FileDiff f : s) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                f.writeText(o);
                sb.append(o.toString(StandardCharsets.UTF_8));
            }
        }
        return sb.toString();
    }

    @Test
    void abortPolicyRefusesReadingTheCensoredRevisionButNotTheRest() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("s11cen");
        try {
            String[] c = fixture(work.resolve("r"), null);
            NodeId n0 = NodeId.fromHex(c[0]);
            NodeId n1 = NodeId.fromHex(c[1]);
            NodeId n2 = NodeId.fromHex(c[2]);
            try (Hg h = Hg.open(work.resolve("r"), options())) {
                expectCensored(() -> h.cat().setRevision(n1).setPath("x").call());
                expectCensored(() -> h.cat().setRevision(n1).setPath("x").copyTo(new ByteArrayOutputStream()));
                expectCensored(() -> {
                    try (var in = h.cat().setRevision(n1).setPath("x").openStream()) {
                        in.readAllBytes();
                    }
                });
                // neighboring revisions can be read
                assertThat(new String(h.cat().setRevision(n0).setPath("x").call(), StandardCharsets.UTF_8)).isEqualTo("secret1\n");
                assertThat(new String(h.cat().setRevision(n2).setPath("x").call(), StandardCharsets.UTF_8)).isEqualTo("three\n");
                assertThat(new String(h.cat().setRevision(n1).setPath("y").call(), StandardCharsets.UTF_8)).isEqualTo("keep\n");
                // diff: rejected, because the censored revision must be read whichever side it is on (hg aborts)
                expectCensored(() -> diffText(h, n0, n1));
                expectCensored(() -> diffText(h, n1, n2));
                // a comparison that does not go through the censored revision works (hg diff -r 0 -r 2 succeeds too)
                assertThat(diffText(h, n0, n2)).contains("-secret1\n").contains("+three\n");
                // archive: rejected, and nothing is left behind
                Path out = work.resolve("a.tar");
                expectCensored(() -> h.archive().setRevision(new RevisionSelector.Node(n1)).setFormat(ArchiveFormat.TAR).setDestination(out).call());
                assertThat(out).doesNotExist();
                Path files = work.resolve("af");
                expectCensored(() -> h.archive().setRevision(new RevisionSelector.Node(n1)).setFormat(ArchiveFormat.FILES).setDestination(files).call());
                assertThat(files).doesNotExist();
                // operations that do not read it work
                List<String> names = new ArrayList<>();
                try (var m = h.manifest().setRevision(n1).call()) {
                    m.forEach(e -> names.add(e.toString()));
                }
                assertThat(names).hasSize(2);
                try (var st = h.status().setFrom(n0).setTo(n1).call()) {
                    List<String> s = new ArrayList<>();
                    st.forEach(e -> s.add(e.toString()));
                    assertThat(s).hasSize(1);
                }
                try (var log = h.log().setStart(n2).setPath("x").call()) {
                    int count = 0;
                    for (var cs : log) {
                        assertThat(cs).isNotNull();
                        count++;
                    }
                    assertThat(count).isEqualTo(3);
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A value other than ignore (warn, bogus, IGNORE, Ignore) is not an error but behaves like abort. */
    @Test
    void policyValuesOtherThanIgnoreBehaveAsAbort() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        for (String value : new String[] {"warn", "bogus", "IGNORE", "Ignore"}) {
            Path work = SafeFiles.newTempDir("s11cen");
            try {
                String[] c = fixture(work.resolve("r"), "[censor]\npolicy = " + value + "\n");
                NodeId n1 = NodeId.fromHex(c[1]);
                try (Hg h = Hg.open(work.resolve("r"), options())) {
                    expectCensored(() -> h.cat().setRevision(n1).setPath("x").call());
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @Test
    void ignorePolicyReadsTheCensoredRevisionAsEmpty() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("s11cen");
        try {
            String[] c = fixture(work.resolve("r"), "[censor]\npolicy = ignore\n");
            NodeId n0 = NodeId.fromHex(c[0]);
            NodeId n1 = NodeId.fromHex(c[1]);
            NodeId n2 = NodeId.fromHex(c[2]);
            try (Hg h = Hg.open(work.resolve("r"), options())) {
                assertThat(h.cat().setRevision(n1).setPath("x").call()).isEmpty();
                assertThat(h.cat().setRevision(n1).setPath("x").size()).isZero();
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                assertThat(h.cat().setRevision(n1).setPath("x").copyTo(o)).isZero();
                // hg diff -r 0 -r 1: compared against the empty side; hg diff -r 1 -r 2: three from the empty side
                String d01 = diffText(h, n0, n1);
                assertThat(d01).contains("@@ -1,1 +0,0 @@").contains("-secret1\n");
                String d12 = diffText(h, n1, n2);
                assertThat(d12).contains("@@ -0,0 +1,1 @@").contains("+three\n");
                // archive: an empty file
                Path out = work.resolve("a.tar");
                h.archive().setRevision(new RevisionSelector.Node(n1)).setFormat(ArchiveFormat.TAR).setDestination(out).setMeta(false).setPrefix(".").call();
                var entries = ArchiveReader.read(out, "tar");
                assertThat(entries).extracting(e -> e.get("name")).contains("x", "y");
                assertThat(entries.stream().filter(e -> "x".equals(e.get("name"))).findFirst().orElseThrow()).containsEntry("size", 0L);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
