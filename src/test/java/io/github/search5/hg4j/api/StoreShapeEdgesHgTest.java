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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.verify.VerifyProblem;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Arrays;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Compares repository shape edge cases (U-S15-1, U-S14-6, U-S01-6) with hg 7.2. */
class StoreShapeEdgesHgTest {
    private static TestHg.Out hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o;
    }

    private static Path init(Path dir, String name, String... config) throws Exception {
        String[] args = Arrays.copyOf(config, config.length + 2);
        args[config.length] = "init";
        args[config.length + 1] = name;
        hg(dir, args);
        return dir.resolve(name);
    }

    private static void commit(Path repo, String file, String text, String message) throws Exception {
        Files.writeString(repo.resolve(file), text);
        hg(repo, "ci", "-qAm", message, "-u", "t", "-d", "100 0");
    }

    /** A changeset whose file list names a file absent from the manifest (S15 V-8c). Built by editing one revision of an uncompressed changelog. */
    @Test
    void aFileListThatDoesNotAgreeWithTheManifestIsReported() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("shape-v-");
        try {
            Path r = init(dir, "r", "--config", "format.use-persistent-nodemap=no");
            commit(r, "a", "a\n", "one");
            Path index = r.resolve(".hg/store/00changelog.i");
            Path data = r.resolve(".hg/store/00changelog.d");
            byte[] stored = Files.readAllBytes(data);
            assertThat(stored[0]).isEqualTo((byte) 'u');
            String text = new String(stored, 1, stored.length - 1, StandardCharsets.ISO_8859_1);
            assertThat(text).contains("\na\n\n");
            byte[] changed = text.replace("\na\n\n", "\na\nzz\n\n").getBytes(StandardCharsets.ISO_8859_1);
            byte[] out = new byte[changed.length + 1];
            out[0] = 'u';
            System.arraycopy(changed, 0, out, 1, changed.length);
            Files.write(data, out);
            byte[] entry = Files.readAllBytes(index);
            ByteBuffer b = ByteBuffer.wrap(entry);
            b.putInt(8, out.length);
            b.putInt(12, changed.length);
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            sha.update(new byte[40]);
            b.put(32, sha.digest(changed));
            Files.write(index, entry);

            TestHg.Out theirs = TestHg.run(r, "verify");
            assertThat(theirs.rc()).isNotZero();
            assertThat(theirs.out()).contains("zz@0: in changeset but not in manifest");
            try (Hg h = Hg.open(r)) {
                var report = h.verify().call();
                assertThat(report.ok()).isFalse();
                assertThat(report.problems()).extracting(VerifyProblem::target, VerifyProblem::description)
                        .anyMatch(t -> t.toList().get(0).equals("zz")
                                && t.toList().get(1).equals("in changeset but not in manifest"));
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** A commit onto a legacy layout (persistent-nodemap, share, no store) has the same node as hg's equivalent commit, and hg accepts the result in verify. */
    @Test
    void commitsToNodemapSharedAndOldLayoutRepositoriesMatchHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("shape-c-");
        try {
            String[][] shapes = {
                    {"--config", "format.use-persistent-nodemap=yes", "--config", "storage.revlog.persistent-nodemap.slow-path=allow"},
                    {"--config", "format.usestore=no"},
                    {"--config", "extensions.share="}};
            int i = 0;
            for (String[] shape : shapes) {
                boolean share = shape[1].startsWith("extensions.share");
                String[] mine = new String[2];
                Path[] repos = new Path[2];
                for (int side = 0; side < 2; side++) {
                    Path base = init(dir, "base" + i + side, share ? new String[0] : shape);
                    if (shape[1].contains("nodemap")) {
                        Files.writeString(base.resolve(".hg/hgrc"), "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n");
                    }
                    commit(base, "a", "a\n", "one");
                    if (share) {
                        hg(dir, "--config", "extensions.share=", "share", base.toString(), "share" + i + side);
                        base = dir.resolve("share" + i + side);
                    }
                    repos[side] = base;
                }
                commit(repos[0], "d", "d\n", "two");
                mine[0] = hg(repos[0], "log", "-r", "tip", "-T", "{node}").out().trim();
                String parent = hg(repos[1], "log", "-r", "tip", "-T", "{node}").out().trim();
                try (Hg h = Hg.open(repos[1])) {
                    mine[1] = h.commit().setParent(new ParentSpec.Node(io.github.search5.hg4j.NodeId.fromHex(parent)))
                            .setUser(new HgUser("t")).setMessage("two").setDate(OffsetDateTime.parse("1970-01-01T00:01:40Z"))
                            .addChange(new FileChange.Put(RepoPath.of("d"),
                                    () -> new ByteArrayInputStream("d\n".getBytes(StandardCharsets.UTF_8)), null))
                            .call().node().toString();
                }
                assertThat(mine[1]).as(shape[1]).isEqualTo(mine[0]);
                assertThat(hg(repos[1], "log", "-r", mine[1], "-T", "{node}").out().trim()).isEqualTo(mine[1]);
                hg(repos[1], "verify", "-q");
                i++;
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** A filelog revision with a null first parent and a second parent (re-copied from a merge commit) keeps the same parent order after being received. */
    @Test
    void aFileRevisionWithOnlyASecondParentKeepsItsParentOrderWhenReceived() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("shape-p-");
        try {
            Path src = init(dir, "src");
            commit(src, "a", "a\n", "base");
            commit(src, "b", "q\n", "q");
            hg(src, "up", "-qr0");
            commit(src, "c", "p\n", "p");
            hg(src, "merge", "-qr1");
            hg(src, "cp", "-f", "a", "b");
            hg(src, "ci", "-qm", "m", "-u", "t", "-d", "100 0");
            String index = hg(src, "debugindex", "b").out();
            assertThat(index.lines().anyMatch(l -> l.split("\\s+").length == 6 && l.split("\\s+")[4].equals("000000000000")
                    && !l.split("\\s+")[5].equals("000000000000"))).as(index).isTrue();
            Path dst = init(dir, "dst");
            var options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
            try (Hg h = Hg.open(dst, options)) {
                h.pull().setSource(src.toString()).call();
            }
            assertThat(hg(dst, "debugindex", "b").out()).isEqualTo(index);
            hg(dst, "verify", "-q");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** If {@code .hgsigs} is a symlink, the target's text is read as lines; if it is a directory, it behaves as if the file were absent (S12 R-11; R3b3-36). */
    @Test
    void sigLinesFollowTheCatRulesForASymlinkAndAFolder() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("shape-s-");
        try {
            Path r = init(dir, "r");
            Files.createSymbolicLink(r.resolve(".hgsigs"), Path.of("target-text"));
            hg(r, "ci", "-qAm", "link", "-u", "t", "-d", "100 0");
            hg(r, "rm", ".hgsigs");
            Files.createDirectories(r.resolve(".hgsigs"));
            commit(r, ".hgsigs/x", "x\n", "folder");
            try (Hg h = Hg.open(r)) {
                try (var lines = h.sigLinesAt().setRevision(new io.github.search5.hg4j.RevisionSelector.Rev(0)).call()) {
                    assertThat(lines).hasSize(1);
                }
                try (var lines = h.sigLinesAt().setRevision(new io.github.search5.hg4j.RevisionSelector.Rev(1)).call()) {
                    assertThat(lines).isEmpty();
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** Newlines and carriage returns in extra values, and backslashes in keys and values, are encoded when stored and hg reads them back (a newline or NUL in a key, or a NUL in a value, is refused under S17 D-17 and tested by RT-56) (S01 F-50; R3b2-35). */
    @Test
    void extraKeysAndValuesWithControlBytesAreReadByHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("shape-x-");
        try {
            Path r = init(dir, "r");
            try (Hg h = Hg.open(r)) {
                h.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t")).setMessage("m")
                        .addExtra("k\\ey", "a\\b\nc\rd".getBytes(StandardCharsets.UTF_8))
                        .addChange(new FileChange.Put(RepoPath.of("f"), () -> new ByteArrayInputStream(new byte[] {'f'}), null))
                        .call();
            }
            hg(r, "verify", "-q");
            assertThat(hg(r, "log", "-r", "0", "-T", "{get(extras, 'k\\\\ey')}").out()).isEqualTo("a\\b\nc\rd");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
