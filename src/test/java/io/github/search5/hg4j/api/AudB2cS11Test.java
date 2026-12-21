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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.TreeEntry;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.query.DiffOptions;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** AUD-B2c: deviations found by comparing each rule sentence of S11 with the code line by line. Expected values come from the specification and from observing a real hg 7.2. */
class AudB2cS11Test {
    private Path dir;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        dir = SafeFiles.newTempDir("audb2c11-");
        repo = dir.resolve("r");
        assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
    }

    @AfterEach
    void tearDown() throws Exception {
        HeapInjection.at = null;
        if (dir != null) {
            SafeFiles.deleteTree(dir);
        }
    }

    private String hg(String... a) throws Exception {
        List<String> args = new ArrayList<>(List.of("-R", repo.toString()));
        args.addAll(Arrays.asList(a));
        TestHg.Out out = TestHg.run(repo, args.toArray(String[]::new));
        assertThat(out.rc()).as(String.join(" ", a) + ": " + out.out()).isZero();
        return out.out();
    }

    private void file(String name, String content) throws IOException {
        Files.createDirectories(repo.resolve(name).getParent());
        Files.writeString(repo.resolve(name), content);
    }

    private NodeId commit(String message) throws Exception {
        hg("commit", "-q", "-A", "-m", message, "-u", "t", "-d", "0 0");
        return NodeId.fromHex(hg("log", "-r", ".", "-T", "{node}").trim());
    }

    /** Creates a file whose name is the single ISO-8859-1 byte {@code 0xE9}. */
    private void latinFile(String content) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "printf '%s' \"$1\" > \"$(printf 'g\\351')\"", "sh", content)
                .directory(repo.toFile()).inheritIO().start();
        assertThat(p.waitFor()).isZero();
    }

    /** R-4, T-1: an empty string is a not-found error, even if a tag with an empty name exists. */
    @Test
    void theEmptyStringDoesNotResolveToTheEmptyNamedTag() throws Exception {
        file("a", "a\n");
        NodeId one = commit("a");
        file(".hgtags", one + " \n");
        commit("tag");
        try (Hg h = Hg.open(repo)) {
            assertThatThrownBy(() -> h.resolve().setName("").call()).isInstanceOf(HgException.class)
                    .extracting(e -> ((HgException) e).kind()).isEqualTo(HgErrorKind.UNKNOWN);
        }
    }

    /** R-3, R-5 (D-25): in the default scope a hidden (obsolete) secret changeset is treated as absent by full node and by prefix. */
    @Test
    void aHiddenSecretChangesetIsAbsentByNodeAndPrefix() throws Exception {
        file("a", "a\n");
        commit("a");
        file("a", "b\n");
        NodeId secret = commit("b");
        hg("phase", "-q", "-f", "-s", "-r", ".");
        hg("update", "-q", "-r", "0");
        hg("--config", "experimental.evolution=all", "debugobsolete", secret.toString());
        try (Hg h = Hg.open(repo)) {
            for (String spec : new String[] {secret.toString(), secret.toString().substring(0, 12)}) {
                assertThatThrownBy(() -> h.resolve().setName(spec).call()).isInstanceOf(HgException.class)
                        .hasMessage("unknown revision '" + spec + "'");
            }
        }
    }

    /** TR-5, TR-9: passing the path text of the previous response back as the continuation key returns only the following entries, even after a non-UTF-8 name. */
    @Test
    void treePagingContinuesAfterANonUtf8Name() throws Exception {
        latinFile("x");
        file("z", "z\n");
        commit("a");
        try (Hg h = Hg.open(repo)) {
            List<String> seen = new ArrayList<>();
            String after = null;
            for (int page = 0; page < 4; page++) {
                var tree = h.tree().setRevision(new RevisionSelector.Tip()).setMaxEntries(1);
                if (after != null) {
                    tree.setAfterKey(after);
                }
                try (HgCursor<TreeEntry> c = tree.call()) {
                    List<TreeEntry> got = new ArrayList<>();
                    c.forEach(got::add);
                    if (got.isEmpty()) {
                        break;
                    }
                    after = got.get(0).path();
                    seen.add(after);
                }
            }
            assertThat(seen).containsExactly("gé", "z");
        }
    }

    /** DF-3, DF-12: passing an entry's path text back as a filter selects that entry even when the name is not UTF-8 (the same holds for status). */
    @Test
    void aNonUtf8PathStringWorksAsAFilter() throws Exception {
        file("z", "z\n");
        NodeId a = commit("a");
        latinFile("x\n");
        file("z", "zz\n");
        NodeId b = commit("b");
        try (Hg h = Hg.open(repo)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThat(h.diff().setFrom(a).setTo(b).setPaths(List.of("gé")).copyTo(out).files()).isEqualTo(1);
            try (var c = h.status().setFrom(a).setTo(b).setPaths(List.of("gé")).call()) {
                List<String> paths = new ArrayList<>();
                c.forEach(s -> paths.add(s.path()));
                assertThat(paths).containsExactly("gé");
            }
        }
    }

    private String gitDiff(NodeId changeset) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Hg h = Hg.open(repo)) {
            h.diff().setChangeset(changeset).setOptions(DiffOptions.builder().git(true).build()).copyTo(out);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** DF-14, DF-16: renaming a binary file without changing its content yields only the header. The tab in the {@code ---} and {@code +++} lines follows the path on that line. */
    @Test
    void gitHeadersOfRenamesMatchHg() throws Exception {
        file("bin", "a\u0000b");
        file("sp ace", "x\ny\n");
        file("plain", "p\n");
        commit("a");
        hg("mv", "-q", "bin", "bin2");
        hg("mv", "-q", "sp ace", "nospace");
        file("nospace", "x\ny\nz\n");
        hg("mv", "-q", "plain", "new name");
        file("new name", "p\nq\n");
        NodeId b = commit("b");
        assertThat(gitDiff(b)).isEqualTo(hg("diff", "--git", "-c", "1"));
    }

    /** DF-10, DF-40: when both sides have the same oid the content is identical, so there is no entry. */
    @Test
    void anUnchangedLfsContentHasNoItem() throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\ntrack = path:f\nusercache = " + dir.resolve("cache") + "\n");
        file("f", "one\n");
        NodeId a = commit("a");
        file("f", "two\n");
        commit("b");
        file("f", "one\n");
        NodeId c = commit("c");
        try (Hg h = Hg.open(repo)) {
            for (boolean git : new boolean[] {false, true}) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                h.diff().setFrom(a).setTo(c).setOptions(DiffOptions.builder().git(git).build()).copyTo(out);
                assertThat(out.toString(StandardCharsets.UTF_8)).as("git=" + git).isEmpty();
            }
        }
    }

    /** A-1: the default prefix strips every suffix of the archive kind, such as {@code .tgz}, regardless of case. The {@code files} kind takes no prefix. */
    @Test
    void archivePrefixesFollowHg() throws Exception {
        file("a", "a\n");
        commit("a");
        try (Hg h = Hg.open(repo)) {
            for (var e : new String[][] {{"x.tgz", "x/a"}, {"y.tbz2", "y.tbz2"}}) {
                Path dest = dir.resolve(e[0]);
                h.archive().setRevision(new RevisionSelector.Tip()).setDestination(dest).setMeta(false).call();
                if (e[0].endsWith("tgz")) {
                    try (var in = new GZIPInputStream(Files.newInputStream(dest))) {
                        assertThat(new String(in.readNBytes(100), StandardCharsets.US_ASCII).trim()).startsWith(e[1]);
                    }
                } else {
                    try (var in = new io.github.search5.hg4j.internal.compress.Bzip2InputStream(Files.newInputStream(dest))) {
                        assertThat(new String(in.readNBytes(100), StandardCharsets.US_ASCII).trim()).startsWith("y/a");
                    }
                }
            }
            assertThatThrownBy(() -> h.archive().setRevision(new RevisionSelector.Tip()).setDestination(dir.resolve("out"))
                    .setFormat(ArchiveFormat.FILES).setPrefix("p").call()).isInstanceOf(HgException.class);
            assertThat(dir.resolve("out")).doesNotExist();
        }
    }

    /** D-4: if creation fails midway, the half-written destination is removed, even when it was overwriting an existing file. */
    @Test
    void aFailedArchiveDoesNotLeaveAHalfWrittenDestination() throws Exception {
        file("a", "a\n");
        commit("a");
        Path dest = dir.resolve("old.tar");
        Files.writeString(dest, "previous");
        HeapInjection.at = "archive.member"::equals;
        try (Hg h = Hg.open(repo)) {
            assertThatThrownBy(() -> h.archive().setRevision(new RevisionSelector.Tip()).setDestination(dest).call())
                    .isInstanceOf(HgException.class);
        }
        assertThat(dest).doesNotExist();
    }

    /** H-8a: a log that follows file history does not read the text of file revisions whose first parent exists, since they cannot hold a copy record. */
    @Test
    void followingAFileDoesNotReadRevisionsThatCannotHoldACopyRecord() throws Exception {
        file("f", "one\n");
        commit("a");
        file("f", "one\ntwo\n");
        NodeId b = commit("b");
        Path index = repo.resolve(".hg/store/data/f.i");
        byte[] raw = Files.readAllBytes(index);
        int first = java.nio.ByteBuffer.wrap(raw, 8, 4).getInt();
        raw[64 + first + 64] = 'Z'; // corrupt the compression type of the second revision so it is unknown
        Files.write(index, raw);
        try (Hg h = Hg.open(repo); HgCursor<Changeset> c = h.log().setStart(b).setPath("f").setFollow(true).call()) {
            List<Changeset> got = new ArrayList<>();
            c.forEach(got::add);
            assertThat(got).hasSize(2);
        }
    }

    /** DF-5, D-16: dates in the header do not depend on the locale. */
    @Test
    void diffDatesDoNotFollowTheLocale() {
        java.util.Locale before = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"));
            assertThat(io.github.search5.hg4j.internal.diff.DiffDates.format(1000000000, -3600))
                    .isEqualTo("Sun Sep 09 02:46:40 2001 +0100");
        } finally {
            java.util.Locale.setDefault(before);
        }
    }
}
