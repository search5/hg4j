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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.MergeOutcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Merges whose inputs ordinary writes cannot produce. Requires {@code hg} (tests are skipped without it); the repositories are
 * built with {@link RepoBuilder}. One case merges LFS pointers whose {@code size} line is missing or disagrees with the stored
 * object. The other merges a file whose path ({@code .hg/x}) is dangerous but already in history (S13 C-14: a name inherited
 * from a parent is kept as it is).
 */
class RawInputMergeTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String BASE = "1\n2\n3\n4\n5\n6\n7\n8\n";
    private static final String OURS = "1\nO\n3\n4\n5\n6\n7\n8\n";
    private static final String THEIRS = "1\n2\n3\n4\n5\n6\nT\n8\n";
    private static final String MERGED = "1\nO\n3\n4\n5\n6\nT\n8\n";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static Map<String, byte[]> one(String path, String text) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put(path, text.getBytes(StandardCharsets.ISO_8859_1));
        return m;
    }

    private static NodeId node(Path root, int rev) throws Exception {
        return NodeId.fromHex(TestHg.run(root, "--hidden", "log", "-r", String.valueOf(rev), "-T", "{node}").out().trim());
    }

    private static MergeOutcome merge(Path root) throws Exception {
        try (Hg hg = Hg.open(root, options())) {
            return hg.merge().setP1(node(root, 1)).setP2(node(root, 2)).setUser(USER).setMessage("m").setDate(WHEN).call();
        }
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.ISO_8859_1)));
    }

    /** Stores {@code body} as an LFS object in the repository and returns the pointer text; if {@code size} is null the pointer has no size line. */
    private static String pointer(Path root, String body, Long size) throws Exception {
        String oid = sha256(body);
        Path object = root.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
        Files.createDirectories(object.getParent());
        Files.writeString(object, body, StandardCharsets.ISO_8859_1);
        return "version https://git-lfs.github.com/spec/v1\noid sha256:" + oid + "\n" + (size == null ? "" : "size " + size + "\n")
                + "x-is-binary 0\n";
    }

    /** An LFS pointer with a missing or wrong size is either rejected without changes or merged into the correct text. */
    @Test
    void size_가_없거나_다른_LFS_포인터의_병합은_거절하거나_옳은_글을_만든다() throws Exception {
        assumeTrue(TestHg.available());
        Long right = (long) THEIRS.length();
        for (Long size : new Long[] {right, null, 1L, 1_000_000L, 1L << 40, 0L}) {
            RepoBuilder repo = new RepoBuilder();
            try {
                Files.writeString(repo.root.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
                Files.writeString(repo.root.resolve(".hg/store/requires"), "lfs\n", java.nio.file.StandardOpenOption.APPEND);
                repo.fileFlags = p -> 0x2000;
                repo.commit(one("t.bin", pointer(repo.root, BASE, (long) BASE.length())), -1, -1, 0);
                repo.saveState();
                repo.commit(one("t.bin", pointer(repo.root, OURS, (long) OURS.length())), 0, -1, 0);
                repo.restoreState();
                repo.commit(one("t.bin", pointer(repo.root, THEIRS, size)), 0, -1, 0);
                long before = Files.size(repo.root.resolve(".hg/store/00changelog.i"));
                try {
                    MergeOutcome out = merge(repo.root);
                    assertThat(out).as("size " + size).isInstanceOf(MergeOutcome.Created.class);
                    String hex = ((MergeOutcome.Created) out).node().toHex();
                    try (Hg hg = Hg.open(repo.root, options())) {
                        assertThat(new String(hg.cat().setRevision(NodeId.fromHex(hex)).setPath("t.bin").call(), StandardCharsets.ISO_8859_1))
                                .as("size " + size).isEqualTo(MERGED);
                    }
                } catch (HgException e) {
                    assertThat(size).as("옳은 size 는 거절하지 않는다: " + e).isNotEqualTo(right);
                    assertThat(Files.size(repo.root.resolve(".hg/store/00changelog.i"))).isEqualTo(before);
                    assertThat(Files.exists(repo.root.resolve(".hg/store/journal"))).isFalse();
                }
            } finally {
                repo.cleanup();
            }
        }
    }

    /** A file whose dangerous path is already in history is merged with its name unchanged. */
    @Test
    void 이력에_든_위험_경로의_파일은_이름을_그대로_두고_병합한다() throws Exception {
        assumeTrue(TestHg.available());
        RepoBuilder repo = new RepoBuilder();
        try {
            repo.commit(one("d/.hg/x", BASE), -1, -1, 0);
            repo.saveState();
            repo.commit(one("d/.hg/x", OURS), 0, -1, 0);
            repo.restoreState();
            repo.commit(one("d/.hg/x", THEIRS), 0, -1, 0);
            MergeOutcome out = merge(repo.root);
            assertThat(out).isInstanceOf(MergeOutcome.Created.class);
            try (Hg hg = Hg.open(repo.root, options())) {
                assertThat(new String(hg.cat().setRevision(((MergeOutcome.Created) out).node()).setPath("d/.hg/x").call(),
                        StandardCharsets.ISO_8859_1)).isEqualTo(MERGED);
            }
        } finally {
            repo.cleanup();
        }
    }
}
