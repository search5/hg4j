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
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Pins behavior that must survive merging duplicated code: the bytes written to phaseroots on each path that writes it, and the order and errors of signature target validation. */
class DedupePinTest {
    private static final HgUser USER = new HgUser("a <a@example.com>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final byte[] FAKE_SIGNATURE = {(byte) 0x88, 4, 3, 0, 0, 0};

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static NodeId commit(Hg hg, ParentSpec parent, Phase phase, String file) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setDate(WHEN).setMessage(file).setPhase(phase)
                .addChange(new FileChange.Put(file, FileContent.of((file + "\n").getBytes(StandardCharsets.UTF_8)), null))
                .call().node();
    }

    private static String roots(Path repo) throws Exception {
        return Files.readString(repo.resolve(".hg/store/phaseroots"), StandardCharsets.US_ASCII);
    }

    @Test
    void phaserootsBytesOfEveryWriter() throws Exception {
        Path work = SafeFiles.newTempDir("dedupe-phase");
        try {
            Path src = work.resolve("src");
            Path dst = work.resolve("dst");
            Hg.init().setDirectory(src).setOptions(options()).call().close();
            Hg.init().setDirectory(dst).setOptions(options()).call().close();
            Files.writeString(src.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
            try (Hg hg = Hg.open(src, options())) {
                NodeId base = commit(hg, new ParentSpec.Root(), Phase.DRAFT, "base");
                NodeId d1 = commit(hg, new ParentSpec.Node(base), Phase.DRAFT, "d1");
                NodeId s1 = commit(hg, new ParentSpec.Node(base), Phase.SECRET, "s1");
                NodeId d2 = commit(hg, new ParentSpec.Node(base), Phase.DRAFT, "d2");
                // a commit writes only the minimal roots in phaseroots, in numeric order (S10 B-7)
                assertThat(roots(src)).isEqualTo("1 " + base + "\n2 " + s1 + "\n");
                // a local phase move rewrites the whole file
                hg.phase().setRevisions(List.of(base)).setPhase(Phase.PUBLIC).call();
                assertThat(roots(src)).isEqualTo("1 " + d1 + "\n1 " + d2 + "\n2 " + s1 + "\n");
                // receiving (applying a changegroup)
                try (Hg other = Hg.open(dst, options())) {
                    other.pull().setSource(src.toString()).call();
                }
                assertThat(roots(dst)).isEqualTo("1 " + d1 + "\n1 " + d2 + "\n");
                // graft landing
                Files.writeString(src.resolve(".hg/hgrc"), "[phases]\npublish = false\nnew-commit = secret\n");
                try (Hg again = Hg.open(src, options())) {
                    again.includingSecret().graft().setDestination(d2).setSources(List.of(d1)).setUser(USER).setDate(WHEN).call();
                }
                String after = roots(src);
                assertThat(after).startsWith("1 " + d1 + "\n1 " + d2 + "\n2 " + s1 + "\n2 ").hasLineCount(4);
                // A commit rewrites phaseroots entirely: minimal roots only, in numeric order (S10 B-7); redundant lines do not survive
                String redundant = after + "1 " + d1 + "\n";
                Files.writeString(src.resolve(".hg/store/phaseroots"), redundant);
                NodeId s2 = commit(hg, new ParentSpec.Node(d1), Phase.SECRET, "s2");
                assertThat(roots(src)).isEqualTo(after + "2 " + s2 + "\n");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void signTargetChecksKeepTheirOrderAndMessages() throws Exception {
        Path work = SafeFiles.newTempDir("dedupe-sign");
        try {
            Path dir = work.resolve("repo");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            try (Hg hg = Hg.open(dir, options())) {
                NodeId base = commit(hg, new ParentSpec.Root(), Phase.DRAFT, "base");
                NodeId zero = NodeId.fromHex("0".repeat(40));
                NodeId missing = NodeId.fromHex("1".repeat(40));
                List<String> calls = new ArrayList<>();
                assertSign(hg, calls, List.of(), HgErrorKind.EMPTY, "no target to sign");
                assertSign(hg, calls, List.of(zero, missing), HgErrorKind.NULL, "cannot sign the null revision");
                assertSign(hg, calls, List.of(missing, zero), HgErrorKind.UNKNOWN, null);
                assertThat(calls).isEmpty();
                // Pre-built signatures: target validation runs before signature shape validation, and the signature lines are built before the lock is taken
                assertThatThrownBy(() -> hg.sign().setLocal(true).setTargets(List.of(base, zero))
                        .setSignatures(List.of(new byte[0], FAKE_SIGNATURE)).call())
                        .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NULL));
                assertThatThrownBy(() -> hg.sign().setLocal(true).setTargets(List.of(base))
                        .setSignatures(List.of(new byte[0])).call())
                        .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.SIGNATURE));
                assertThat(dir.resolve(".hg/localsigs")).doesNotExist();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void assertSign(Hg hg, List<String> calls, List<NodeId> targets, HgErrorKind kind, String message) {
        assertThatThrownBy(() -> hg.sign().setLocal(true).setTargets(targets).setSigner(text -> {
            calls.add("sign");
            return FAKE_SIGNATURE;
        }).call()).isInstanceOfSatisfying(HgException.class, e -> {
            assertThat(e.kind()).isEqualTo(kind);
            if (message != null) {
                assertThat(e.getMessage()).isEqualTo(message);
            }
        });
    }
}
