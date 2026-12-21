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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.model.DiffSummary;
import io.github.search5.hg4j.model.FileDiff;
import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffFormat;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.query.DiffOptions;
import io.github.search5.hg4j.query.DiffStatus;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import vectors.DiffText;
import vectors.Vectors;

/** Checks the public {@code Hg.diff()} (structured stream and text output) against the recorded expected answers. */
class S11PublicDiffTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final Map<String, Hg> HANDLES = new HashMap<>();

    private static Hg hg(String repo, boolean secret) throws Exception {
        String key = repo + (secret ? "+s" : "");
        Hg h = HANDLES.get(key);
        if (h == null) {
            Hg base = HANDLES.get(repo);
            if (base == null) {
                Path dir = Vectors.bundle("S11", "diff-repos.tar.xz").master().resolve(repo);
                if (!java.nio.file.Files.isDirectory(dir)) {
                    dir = Vectors.bundle("S11", "repos.tar.xz").master().resolve(repo);
                }
                base = Hg.open(dir);
                HANDLES.put(repo, base);
            }
            h = secret ? base.includingSecret() : base;
            HANDLES.put(key, h);
        }
        return h;
    }

    @AfterAll
    static void closeAll() {
        HANDLES.entrySet().stream().filter(e -> !e.getKey().endsWith("+s")).forEach(e -> e.getValue().close());
        HANDLES.clear();
    }

    private static DiffOptions options(String opts) {
        DiffOptions.Builder b = DiffOptions.builder();
        if (!opts.equals("-")) {
            for (String t : opts.split(",")) {
                switch (t) {
                    case "g" -> b.git(true);
                    case "n" -> b.noDates(true);
                    case "a" -> b.allText(true);
                    case "w" -> b.ignoreAllSpace(true);
                    case "b" -> b.ignoreSpaceChange(true);
                    case "B" -> b.ignoreBlankLines(true);
                    case "Z" -> b.ignoreSpaceAtEol(true);
                    default -> b.contextLines(Integer.parseInt(t.substring(1)));
                }
            }
        }
        return b.build();
    }

    private static List<byte[]> paths(String s) {
        List<byte[]> out = new ArrayList<>();
        if (!s.equals("-")) {
            for (String h : s.split(",")) {
                out.add(HEX.parseHex(h));
            }
        }
        return out;
    }

    private static void check(List<String> failures, Map<String, Object> row, byte[] text) throws Exception {
        List<?> want = (List<?>) row.get("x");
        byte[] n = DiffText.norm(text);
        String sha = HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(n));
        if (!(sha.equals(want.get(1)) && String.valueOf(n.length).equals(String.valueOf(want.get(2))))) {
            failures.add(row.get("k") + " " + row.get("repo") + " " + row.get("a"));
        }
    }

    @Test
    void textOfDiffAndChangeset() throws Exception {
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> row : Vectors.jsonl("S11", "diff-expected.jsonl.xz")) {
            String k = (String) row.get("k");
            List<?> a = (List<?>) row.get("a");
            if (!(k.equals("diff") || k.equals("diffc") || k.equals("export")) || !"ok".equals(((List<?>) row.get("x")).get(0))) {
                continue;
            }
            if (total++ % 4 != 0) {
                continue; // sample: every fourth row (the internal test runs them all)
            }
            boolean secret = row.get("s") != null;
            Hg hg = hg((String) row.get("repo"), secret);
            DiffCommand cmd = hg.diff();
            if (k.equals("diff")) {
                cmd.setFrom(hg.resolve().setName((String) a.get(0)).call()).setTo(hg.resolve().setName((String) a.get(1)).call());
                cmd.setOptions(options((String) a.get(2)));
                cmd.setRepoPaths(paths((String) a.get(3)).stream().map(io.github.search5.hg4j.RepoPath::ofBytes).toList());
            } else {
                cmd.setChangeset(hg.resolve().setName((String) a.get(0)).call()).setParentIndex(((Number) a.get(1)).intValue());
                cmd.setOptions(options((String) a.get(2)));
                if (k.equals("diffc")) {
                    cmd.setRepoPaths(paths((String) a.get(3)).stream().map(io.github.search5.hg4j.RepoPath::ofBytes).toList());
                } else {
                    cmd.setFormat(DiffFormat.EXPORT);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            cmd.copyTo(out);
            check(failures, row, out.toByteArray());
        }
        assertThat(total).isGreaterThan(100);
        assertThat(failures).as("failures: %s", failures.stream().limit(4).toList()).isEmpty();
    }

    @Test
    void structureStreamAndSummary() throws Exception {
        Hg hg = hg("dfmix", false);
        NodeId a = hg.resolve().setName("1af77d17016a88dc68f983fe72328849b7d5e277").call();
        NodeId b = hg.resolve().setName("b6904e768de4bcb2514813b2cc075177d45adb7f").call();
        List<String> paths = new ArrayList<>();
        long added = 0;
        long removed = 0;
        try (var stream = hg.diff().setFrom(a).setTo(b).setOptions(DiffOptions.builder().git(true).noDates(true).build()).call()) {
            assertThatThrownBy(stream::summary).isInstanceOf(IllegalStateException.class);
            for (FileDiff f : stream) {
                paths.add(f.path());
                if (f.body() instanceof DiffBody.Text t) {
                    added += t.added();
                    removed += t.removed();
                }
                if (f.path().equals("a.txt")) {
                    assertThat(f.status()).isEqualTo(DiffStatus.MODIFIED);
                    ByteArrayOutputStream text = new ByteArrayOutputStream();
                    f.writeText(text);
                    assertThat(text.toString()).startsWith("diff --git a/a.txt b/a.txt\nold mode 100644\nnew mode 100755\n");
                }
            }
            DiffSummary s = stream.summary();
            assertThat(s.files()).isEqualTo(paths.size());
            assertThat(s.added()).isEqualTo(added);
            assertThat(s.removed()).isEqualTo(removed);
            assertThat(s.truncated()).isFalse();
        }
        assertThat(paths).isSorted().contains("a.txt", "b", "b.bin");
    }

    @Test
    void errorsAndLimits() throws Exception {
        Hg hg = hg("dfmix", false);
        NodeId a = hg.resolve().setName("1af77d17016a88dc68f983fe72328849b7d5e277").call();
        NodeId b = hg.resolve().setName("b6904e768de4bcb2514813b2cc075177d45adb7f").call();
        assertThatThrownBy(() -> hg.diff().setFrom(a).setTo(b).setOptions(DiffOptions.builder().contextLines(-1).build()).call())
                .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
        // a second parent on a non-merge changeset
        assertThatThrownBy(() -> hg.diff().setChangeset(b).setParentIndex(2).call())
                .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NOMERGE));
        assertThatThrownBy(() -> hg.diff().setFrom(new RevisionSelector.Any("")).setTo(b).call())
                .isInstanceOf(HgException.class);
        // identical revisions give an empty result
        try (HgCursor<FileDiff> c = hg.diff().setFrom(a).setTo(a).call()) {
            assertThat(c.iterator().hasNext()).isFalse();
        }
        // a one-byte limit per side: every file is reported as too large and the diff carries on
        DiffLimits tiny = DiffLimits.builder().sideMaxBytes(1L).build();
        int tooLarge = 0;
        int files = 0;
        try (var stream = hg.diff().setFrom(a).setTo(b).setLimits(tiny).call()) {
            for (FileDiff f : stream) {
                files++;
                if (f.body() instanceof DiffBody.TooLarge) {
                    tooLarge++;
                }
            }
            assertThat(stream.summary().tooLarge()).isEqualTo(tooLarge);
        }
        assertThat(files).isGreaterThan(3);
        assertThat(tooLarge).isGreaterThan(0);
    }
}
