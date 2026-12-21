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
package io.github.search5.hg4j.internal.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-1, G-3, S01 F-65a: adding a requirement keeps every existing line and adds exactly one line. */
class RequirementsFileTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-requires-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private Path repo(String name, String requires, String storeRequires) throws IOException {
        Path r = tmp.resolve(name);
        Files.createDirectories(r.resolve(".hg/store"));
        Files.writeString(r.resolve(".hg/requires"), requires, StandardCharsets.ISO_8859_1);
        if (storeRequires != null) {
            Files.writeString(r.resolve(".hg/store/requires"), storeRequires, StandardCharsets.ISO_8859_1);
        }
        return r;
    }

    private static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.ISO_8859_1);
    }

    private static long count(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.count();
        }
    }

    @Test
    void shareSafeRepositoryGetsTheLineInStoreRequires() throws Exception {
        Path r = repo("a", "share-safe\n", "dotencode\nfncache\ngeneraldelta\nrevlogv1\nsparserevlog\nstore\n");
        assertThat(RequirementsFile.add(RepoLayout.open(r), "lfs")).isTrue();
        assertThat(read(r.resolve(".hg/store/requires"))).isEqualTo("dotencode\nfncache\ngeneraldelta\nlfs\nrevlogv1\nsparserevlog\nstore\n");
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("share-safe\n");
    }

    @Test
    void repositoryWithoutShareSafeGetsTheLineInRequires() throws Exception {
        Path r = repo("b", "dotencode\nfncache\nrevlogv1\nstore\n", null);
        assertThat(RequirementsFile.add(RepoLayout.open(r), "largefiles")).isTrue();
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("dotencode\nfncache\nlargefiles\nrevlogv1\nstore\n");
    }

    @Test
    void storeLessLayoutKeepsEveryExistingLine() throws Exception {
        Path r = tmp.resolve("old");
        Files.createDirectories(r.resolve(".hg"));
        Files.writeString(r.resolve(".hg/requires"), "revlogv1\n", StandardCharsets.ISO_8859_1);
        assertThat(RequirementsFile.add(RepoLayout.open(r), "lfs")).isTrue();
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("lfs\nrevlogv1\n");
    }

    /** F-65a, F-97a (U-S01-9): in the old layout without a store, largefiles lives in {@code .hg/largefiles} and every requirement line is kept. */
    @Test
    void storeLessLayoutPlacesLargefilesInHgAndKeepsEveryLine() throws Exception {
        Path r = tmp.resolve("oldlf");
        Files.createDirectories(r.resolve(".hg"));
        Files.writeString(r.resolve(".hg/requires"), "revlogv1\ngeneraldelta\n", StandardCharsets.ISO_8859_1);
        RepoLayout layout = RepoLayout.open(r);
        String sha = "0123456789012345678901234567890123456789";
        assertThat(io.github.search5.hg4j.internal.lfs.LargefileDir.of(layout).path(sha)).isEqualTo(layout.hgDir().resolve("largefiles").resolve(sha));
        assertThat(RequirementsFile.add(layout, "largefiles")).isTrue();
        assertThat(read(r.resolve(".hg/requires")).split("\n")).containsExactlyInAnyOrder("revlogv1", "generaldelta", "largefiles");
    }

    @Test
    void alreadyThereChangesNothing() throws Exception {
        Path r = repo("c", "revlogv1\nlfs\nstore\n", null);
        Object key = Files.readAttributes(r.resolve(".hg/requires"), "unix:ino").get("ino");
        assertThat(RequirementsFile.add(RepoLayout.open(r), "lfs")).isFalse();
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("revlogv1\nlfs\nstore\n");
        assertThat(Files.readAttributes(r.resolve(".hg/requires"), "unix:ino").get("ino")).isEqualTo(key);
    }

    @Test
    void unsortedFileKeepsItsOrderAndAppends() throws Exception {
        Path r = repo("d", "store\nrevlogv1\n", null);
        RequirementsFile.add(RepoLayout.open(r), "lfs");
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("store\nrevlogv1\nlfs\n");
    }

    @Test
    void missingFinalNewlineIsRepaired() throws Exception {
        Path r = repo("e", "revlogv1\nstore", null);
        RequirementsFile.add(RepoLayout.open(r), "lfs");
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("lfs\nrevlogv1\nstore\n");
    }

    @Test
    void replacementIsAtomicAndLeavesNoTempFile() throws Exception {
        Path r = repo("f", "revlogv1\nstore\n", null);
        long before = count(r.resolve(".hg"));
        RequirementsFile.add(RepoLayout.open(r), "lfs");
        assertThat(count(r.resolve(".hg"))).isEqualTo(before);
    }

    @Test
    void permissionsAreKept() throws Exception {
        Path r = repo("g", "revlogv1\nstore\n", null);
        Files.setPosixFilePermissions(r.resolve(".hg/requires"), java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
        RequirementsFile.add(RepoLayout.open(r), "lfs");
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(r.resolve(".hg/requires"))))
                .isEqualTo("rw-r-----");
    }

    @Test
    void shareWithoutShareSafeUpdatesOnlyTheShareLikeHg() throws Exception {
        Path src = repo("src", "revlogv1\nstore\n", null);
        Path share = repo("share", "revlogv1\nshared\nstore\n", null);
        Files.writeString(share.resolve(".hg/sharedpath"), src.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
        RequirementsFile.add(RepoLayout.open(share), "lfs");
        // Observed with real hg 7.2: committing the first LFS revision in a share that is not share-safe adds lfs only to the share's requires; the source is untouched
        assertThat(read(src.resolve(".hg/requires"))).isEqualTo("revlogv1\nstore\n");
        assertThat(read(share.resolve(".hg/requires"))).isEqualTo("lfs\nrevlogv1\nshared\nstore\n");
    }

    @Test
    void shareSafeShareUpdatesTheSourceStoreRequires() throws Exception {
        Path src = repo("src", "share-safe\n", "revlogv1\nstore\n");
        Path share = repo("share", "share-safe\nshared\n", null);
        Files.writeString(share.resolve(".hg/sharedpath"), src.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
        RequirementsFile.add(RepoLayout.open(share), "lfs");
        assertThat(read(src.resolve(".hg/store/requires"))).isEqualTo("lfs\nrevlogv1\nstore\n");
        assertThat(read(share.resolve(".hg/requires"))).isEqualTo("share-safe\nshared\n");
    }

    /** R3b3-07: result per shape of requires before the addition (spec: keep existing lines, add exactly one line, no duplicates). */
    @Test
    void existingShapesAreKeptAndOneLineIsAdded() throws Exception {
        // no final line feed: lines are not glued together and the new line goes to its sorted position
        Path a = repo("nonl", "revlogv1\nstore", null);
        RequirementsFile.add(RepoLayout.open(a), "lfs");
        assertThat(read(a.resolve(".hg/requires"))).isEqualTo("lfs\nrevlogv1\nstore\n");
        // unsorted file: the existing order is kept and the new line is appended at the end
        Path b = repo("unsorted", "store\nrevlogv1\n", null);
        RequirementsFile.add(RepoLayout.open(b), "lfs");
        assertThat(read(b.resolve(".hg/requires"))).isEqualTo("store\nrevlogv1\nlfs\n");
        // CRLF: existing lines (with CR) stay byte for byte, the new line ends with LF and takes its sorted position
        Path c = repo("crlf", "revlogv1\r\nstore\r\n", null);
        RequirementsFile.add(RepoLayout.open(c), "lfs");
        assertThat(read(c.resolve(".hg/requires"))).isEqualTo("lfs\nrevlogv1\r\nstore\r\n");
        // a line that already exists (even twice) is not added again
        Path d = repo("dup", "lfs\nlfs\nrevlogv1\nstore\n", null);
        assertThat(RequirementsFile.add(RepoLayout.open(d), "lfs")).isFalse();
        assertThat(read(d.resolve(".hg/requires"))).isEqualTo("lfs\nlfs\nrevlogv1\nstore\n");
        // a requires containing an empty line is already rejected as corrupt when the repository is opened, so it never reaches the addition
        Path e = repo("blank", "revlogv1\n\nstore\n", null);
        assertThatThrownBy(() -> RepoLayout.open(e)).hasMessageContaining("corrupt");
    }

    @Test
    void malformedNamesAreRefused() throws Exception {
        Path r = repo("h", "revlogv1\nstore\n", null);
        for (String bad : new String[] {"", "a b", "lfs\nevil", "-x", "../x", "a\0"}) {
            assertThatThrownBy(() -> RequirementsFile.add(RepoLayout.open(r), bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(read(r.resolve(".hg/requires"))).isEqualTo("revlogv1\nstore\n");
    }
}
