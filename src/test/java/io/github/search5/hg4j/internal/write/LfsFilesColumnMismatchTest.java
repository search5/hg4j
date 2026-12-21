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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.model.LfsFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * For a history whose changeset files column disagrees with the manifest (an old history or one made by another tool), the "changed" mode of
 * {@code Hg.lfsFiles()} trusts the files column. Of the paths in the column, it yields only those that are LFS in that changeset, once each, in byte order
 * of the path. A path missing from the column is not yielded even if the manifest changed, and a path missing from the manifest is skipped without error
 * (when deleted paths are included, only if the parent was LFS). Real hg reads the same column as is with {@code log -T "{files}"}. Since hg has no
 * corresponding command for this mode ({@code files "set:lfs()"} of hg covers the whole manifest), the rules are fixed by the specification (S09 L-16) and this test.
 */
class LfsFilesColumnMismatchTest {
    private static final String HEAD = "version https://git-lfs.github.com/spec/v1\n";

    private static byte[] pointer(char oidChar, int size) {
        return (HEAD + "oid sha256:" + String.valueOf(oidChar).repeat(64) + "\nsize " + size + "\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /** The list of files changed by the second changeset, in a repository where only the files column of the second changeset was replaced by {@code column}. */
    private static List<String> changedBy(String name, List<String> column, boolean includeDeleted) throws Exception {
        RepoBuilder rb = new RepoBuilder("--config", "format.use-persistent-nodemap=false");
        try {
            Files.writeString(rb.hgDir().resolve("store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
            rb.fileFlags = p -> p.equals("p") ? 0 : 0x2000;
            Map<String, byte[]> c0 = new TreeMap<>();
            c0.put("a", pointer('1', 10));
            c0.put("b", pointer('2', 20));
            c0.put("p", "plain\n".getBytes(StandardCharsets.UTF_8));
            rb.commit(c0, -1, -1, 1);
            rb.changesetPatch = text -> {
                // Replace the files column (from after the third line to before the first blank line) as text (the encoder cannot be used because it sorts and removes duplicates)
                String raw = new String(text, StandardCharsets.ISO_8859_1);
                int third = raw.indexOf('\n', raw.indexOf('\n', raw.indexOf('\n') + 1) + 1) + 1;
                int blank = raw.indexOf("\n\n");
                String cut = raw.substring(0, third - 1) + (column.isEmpty() ? "" : "\n" + String.join("\n", column)) + raw.substring(blank);
                return cut.getBytes(StandardCharsets.ISO_8859_1);
            };
            Map<String, byte[]> c1 = new TreeMap<>();
            c1.put("a", pointer('3', 30));
            c1.put("c", pointer('4', 40));
            rb.commit(c1, 0, -1, 2);
            if (TestHg.available()) {
                // Real hg can read the text of the same changeset (the index hash check passes), and the column is exactly what we wrote
                TestHg.Out o = TestHg.run(rb.root, "--config", "extensions.lfs=", "debugdata", "-c", "1");
                assertThat(o.rc()).as(name + " hg 의 changeset 읽기").isZero();
                String raw = o.out();
                int headEnd = raw.indexOf("\n", raw.indexOf("\n", raw.indexOf("\n") + 1) + 1);
                String filesPart = raw.substring(Math.min(headEnd + 1, raw.indexOf("\n\n")), raw.indexOf("\n\n"));
                if (column.isEmpty()) {
                    filesPart = "";
                }
                assertThat(filesPart).as(name + " hg 가 읽은 files 칸").isEqualTo(String.join("\n", column));
            }
            try (Hg hg = Hg.open(rb.root)) {
                List<LfsFile> out = hg.lfsFiles().setRevision(new RevisionSelector.Rev(1)).setMode(LfsMode.CHANGED_BY)
                        .setIncludeDeleted(includeDeleted).call();
                return out.stream().map(f -> f.path() + (f.deleted() ? "(deleted)" : "")).toList();
            }
        } finally {
            SafeFiles.deleteTree(rb.root);
        }
    }

    @Test
    void theFilesColumnIsTrustedAndEachPathIsListedOnce() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Map<String, List<String>> columns = new LinkedHashMap<>();
        columns.put("normal", List.of("a", "c"));
        columns.put("unsorted", List.of("c", "a"));
        columns.put("duplicate", List.of("a", "a", "c", "a"));
        columns.put("ghost-path", List.of("a", "c", "ghost"));
        columns.put("manifest-changed-but-not-listed", List.of("c"));
        columns.put("unchanged-listed", List.of("a", "b", "c", "p"));
        columns.put("empty", List.of());
        Map<String, List<String>> want = new LinkedHashMap<>();
        want.put("normal", List.of("a", "c"));
        want.put("unsorted", List.of("a", "c"));
        want.put("duplicate", List.of("a", "c"));
        want.put("ghost-path", List.of("a", "c"));
        want.put("manifest-changed-but-not-listed", List.of("c"));
        want.put("unchanged-listed", List.of("a", "b", "c"));
        want.put("empty", List.of());
        for (var e : columns.entrySet()) {
            assertThat(changedBy(e.getKey(), e.getValue(), false)).as(e.getKey()).isEqualTo(want.get(e.getKey()));
            // Including deleted files: a path in the column that is not in the manifest is skipped when it is not in the parent either (ghost). A path with a new value is kept as is
            assertThat(changedBy(e.getKey(), e.getValue(), true)).as(e.getKey() + " 지운 것 포함").isEqualTo(want.get(e.getKey()));
        }
    }

    /** R3b3-12: both operations order paths by bytes (even with non-UTF-8 paths mixed in, not by characters). */
    @Test
    void pathsAreOrderedByBytesInBothModes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        RepoBuilder rb = new RepoBuilder("--config", "format.use-persistent-nodemap=false");
        try {
            Files.writeString(rb.hgDir().resolve("store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
            rb.fileFlags = p -> 0x2000;
            Map<String, byte[]> c0 = new TreeMap<>();
            // Keys are ISO-8859-1 text where one byte is one character: "\u00c3\u00a9" is é in UTF-8, "\u00e9" is a single non-UTF-8 byte.
            // For U+FF01 (ef bc 81) and U+10000 (f0 90 80 80), Java character order is the opposite of byte order, and so is the single byte 0xff (resulting text ÿ)
            for (String path : new String[] {"z", "a", "\u00c3\u00a9", "\u00e9", "B", "\u00ff",
                "\u00f0\u0090\u0080\u0080", "\u00ef\u00bc\u0081"}) {
                c0.put(path, pointer((char) ('0' + c0.size()), 5));
            }
            rb.commit(c0, -1, -1, 1);
            try (Hg hg = Hg.open(rb.root)) {
                for (LfsMode mode : LfsMode.values()) {
                    List<String> paths = hg.lfsFiles().setRevision(new RevisionSelector.Rev(0)).setMode(mode).call().stream()
                            .map(LfsFile::path).toList();
                    assertThat(paths).as(mode.toString()).containsExactly("B", "a", "z", "\u00e9", "\u00e9", "\uff01", "\ud800\udc00", "\u00ff");
                }
            }
        } finally {
            SafeFiles.deleteTree(rb.root);
        }
    }
}
