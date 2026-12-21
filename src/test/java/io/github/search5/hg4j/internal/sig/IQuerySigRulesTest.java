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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.Signatures;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.FileMode;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** S12 S-9a, S-9b, R-14, M-2. */
class IQuerySigRulesTest {
    private static final HgUser USER = new HgUser("s <s@example.test>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg open(Path r) throws Exception {
        return Hg.open(r, OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()));
    }

    private static NodeId tip(SigLab lab, Path r) throws Exception {
        return NodeId.fromHex(lab.hgOut(r, null, "log", "-r", "tip", "-T", "{node}").strip());
    }

    private static byte[] storeSnapshot(Path r) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> s = Files.walk(r.resolve(".hg/store"))) {
            for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                sb.append(p).append(' ').append(java.util.Arrays.hashCode(Files.readAllBytes(p))).append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static HgException failureOf(ThrowingRun run) {
        try {
            run.run();
        } catch (HgException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("no failure");
    }

    private interface ThrowingRun {
        void run() throws Exception;
    }

    private static void assertSignRefusedLikeCat(Path r, NodeId parent, byte[] sig, String target) throws Exception {
        byte[] before = storeSnapshot(r);
        try (Hg hg = open(r)) {
            HgException cat = failureOf(() -> hg.cat().setRevision(parent).setPath(".hgsigs").copyTo(new java.io.ByteArrayOutputStream()));
            HgException sign = failureOf(() -> hg.sign().setParent(new ParentSpec.Node(parent)).setTargets(List.of(NodeId.fromHex(target)))
                    .setUser(USER).setDate(WHEN).setSignatures(List.of(sig)).call());
            assertThat(sign.kind()).isEqualTo(cat.kind());
        }
        assertThat(storeSnapshot(r)).isEqualTo(before);
    }

    @Test
    void signingOnAParentWhoseHgsigsCannotBeReadWritesNothing() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            // the LFS object is missing
            Path r = lab.newRepo("lfs");
            Files.writeString(r.resolve(".hgsigs"), "a 0 x\n");
            lab.hgOut(r, null, "--config", "extensions.lfs=", "--config", "lfs.threshold=1", "commit", "-A", "-m", "s", "-u", "u");
            NodeId parent = tip(lab, r);
            try (Stream<Path> s = Files.walk(r.resolve(".hg/store/lfs/objects"))) {
                for (Path p : s.filter(Files::isRegularFile).toList()) {
                    Files.delete(p);
                }
            }
            assertSignRefusedLikeCat(r, parent, sig, lab.node0);
            // a censored revision
            Path c = lab.newRepo("censor");
            Files.writeString(c.resolve(".hgsigs"), "a 0 x\n");
            lab.hgOut(c, null, "commit", "-A", "-m", "s", "-u", "u");
            NodeId signed = tip(lab, c);
            lab.hgOut(c, null, "rm", ".hgsigs");
            lab.hgOut(c, null, "commit", "-m", "rm", "-u", "u");
            lab.hgOut(c, null, "--config", "extensions.censor=", "censor", "-r", signed.toHex(), ".hgsigs");
            assertSignRefusedLikeCat(c, signed, sig, lab.node0);
        }
    }

    @Test
    void aSymlinkHgsigsIsReadAsItsTargetTextByBothReadsAndOnlySigningRefuses() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig = KeyForge.sign(key.signing(), 0, (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII));
            Path r = lab.newRepo("sym");
            NodeId node;
            try (Hg hg = open(r)) {
                node = hg.commit().setParent(new ParentSpec.Node(tip(lab, r))).setUser(USER).setMessage("l").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgsigs",
                                FileContent.of((lab.node0 + " 0 " + SigLab.b64(sig)).getBytes(StandardCharsets.US_ASCII)), FileMode.SYMLINK))
                        .call().node();
                try (HgCursor<SigLine> lines = hg.sigLinesAt().setRevision(new io.github.search5.hg4j.RevisionSelector.Any(node.toHex())).call()) {
                    List<SigLine> all = new ArrayList<>();
                    lines.forEach(all::add);
                    assertThat(all).singleElement().satisfies(l -> {
                        assertThat(l.state()).isEqualTo(SigLine.State.OK);
                        assertThat(l.nodeField()).isEqualTo(lab.node0);
                    });
                }
            }
            assertThat(lab.lib(r, Instant.now(), List.of(key.pub()))).singleElement()
                    .satisfies(e -> assertThat(e.status().name()).isEqualTo("GOOD"));
            // a tree with files under a directory {@code .hgsigs/} has no file {@code .hgsigs}
            Path d = lab.newRepo("dir");
            try (Hg hg = open(d)) {
                NodeId n = hg.commit().setParent(new ParentSpec.Node(tip(lab, d))).setUser(USER).setMessage("d").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgsigs/x", FileContent.of(new byte[] {'x'}), null)).call().node();
                try (HgCursor<SigLine> lines = hg.sigLinesAt().setRevision(new io.github.search5.hg4j.RevisionSelector.Any(n.toHex())).call()) {
                    assertThat(lines.iterator().hasNext()).isFalse();
                }
            }
            assertThat(lab.lib(d, Instant.now(), List.of(key.pub()))).isEmpty();
        }
    }

    @Test
    void nodeAndVersionFieldsKeepEveryByte() throws Exception {
        byte[] line = {(byte) 0xff, 0, '\t', (byte) 0xe9, ' ', (byte) 0xc0, (byte) 0xaf, 0, ' ', 'x', '\n'};
        for (SigFileKind kind : SigFileKind.values()) {
            SigLine l = Signatures.parse(line, kind).get(0);
            assertThat(l.nodeField().getBytes(StandardCharsets.ISO_8859_1)).containsExactly(0xff, 0, '\t', 0xe9);
            assertThat(l.versionField().getBytes(StandardCharsets.ISO_8859_1)).containsExactly(0xc0, 0xaf, 0);
        }
    }

    @Test
    void aFailingInputStreamIsAnExceptionNotAShortResult() {
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("boom");
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw new IOException("boom");
            }
        };
        InputStream in = new SequenceInputStream(new ByteArrayInputStream("a 0 x\n".getBytes(StandardCharsets.US_ASCII)), broken);
        assertThatThrownBy(() -> {
            try (HgCursor<SigLine> c = Signatures.parse(in, SigFileKind.HGSIGS)) {
                c.forEach(l -> { });
            }
        }).hasRootCauseMessage("boom");
    }

    @Test
    void theLineLimitAppliesToEachPieceAfterSplitting() {
        String max = "a".repeat(SigLineParser.MAX_LINE);
        for (String end : new String[] {"\r", "\n", "\r\n", ""}) {
            List<SigLine> at = Signatures.parse((max + end).getBytes(StandardCharsets.US_ASCII), SigFileKind.HGSIGS);
            assertThat(at).singleElement().satisfies(l -> assertThat(l.state()).isNotEqualTo(SigLine.State.TOO_LONG));
            List<SigLine> over = Signatures.parse((max + "a" + end).getBytes(StandardCharsets.US_ASCII), SigFileKind.HGSIGS);
            assertThat(over).singleElement().satisfies(l -> assertThat(l.state()).isEqualTo(SigLine.State.TOO_LONG));
        }
        List<SigLine> two = Signatures.parse((max + "\r" + max).getBytes(StandardCharsets.US_ASCII), SigFileKind.HGSIGS);
        assertThat(two).hasSize(2).noneMatch(l -> l.state() == SigLine.State.TOO_LONG);
    }
}
