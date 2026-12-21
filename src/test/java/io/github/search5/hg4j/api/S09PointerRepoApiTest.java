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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.lfs.LfsFixture;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.model.ObjectKind;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-8a, L-11 to L-13, L-59: reads checked against a repository with a single pointer revision (a missing object, a wrong object, a long pointer text). */
class S09PointerRepoApiTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-pointer-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private static String sha256(byte[] d) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(d));
    }

    private static String tipOf(Hg hg) {
        try {
            return hg.resolve().setName("0").call().toString();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] cat(Hg hg) throws Exception {
        return hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").call();
    }

    @Test
    void presentObjectGivesTheRealContentAndSizeComesFromThePointer() throws Exception {
        byte[] data = "real large content\n".getBytes(StandardCharsets.UTF_8);
        String oid = sha256(data);
        Path repo = LfsFixture.pointerRepo(tmp, "r", LfsPointer.of(oid, data.length, new TreeMap<>()));
        LfsObjectDir.of(RepoLayout.open(repo)).put(oid, new ByteArrayInputStream(data), -1, -1);
        try (Hg hg = Hg.open(repo)) {
            assertThat(cat(hg)).isEqualTo(data);
            assertThat(hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").size()).isEqualTo(data.length);
        }
    }

    @Test
    void missingObjectNamesTheFileAndNeverReturnsThePointerOrEmptyContent() throws Exception {
        String oid = sha256("never stored".getBytes(StandardCharsets.UTF_8));
        Path repo = LfsFixture.pointerRepo(tmp, "r", LfsPointer.of(oid, 12, new TreeMap<>()));
        try (Hg hg = Hg.open(repo)) {
            assertThatThrownBy(() -> cat(hg)).isInstanceOfSatisfying(HgLookupException.class, e -> {
                assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING);
                assertThat(e.missingObjects()).singleElement().satisfies(o -> {
                    assertThat(o.path()).isEqualTo("a");
                    assertThat(o.oid()).isEqualTo(oid);
                    assertThat(o.size()).isEqualTo(12);
                    assertThat(o.kind()).isEqualTo(ObjectKind.LFS);
                    assertThat(o.changeset()).isNotNull();
                    assertThat(o.changeset().toString()).isEqualTo(tipOf(hg));
                });
            });
            // the size is answered from the pointer without the object (L-13)
            assertThat(hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").size()).isEqualTo(12);
        }
    }

    /** Queries other than cat (archive, diff) also report the changeset whose object was meant to be read (S09 L-59). */
    @Test
    void archiveAndDiffNameTheChangesetOfAMissingObject() throws Exception {
        String oid = sha256("never stored".getBytes(StandardCharsets.UTF_8));
        Path repo = LfsFixture.pointerRepo(tmp, "r", LfsPointer.of(oid, 12, new TreeMap<>()));
        try (Hg hg = Hg.open(repo)) {
            String node = tipOf(hg);
            assertThatThrownBy(() -> hg.archive().setRevision(new RevisionSelector.Rev(0)).setFormat(ArchiveFormat.TAR)
                    .setOutput(new java.io.ByteArrayOutputStream()).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.missingObjects())
                            .allSatisfy(o -> assertThat(String.valueOf(o.changeset())).isEqualTo(node)).isNotEmpty());
            var diff = hg.diff().setFrom(io.github.search5.hg4j.NodeId.fromHex("0".repeat(40))).setTo(new RevisionSelector.Rev(0)).call();
            try (diff) {
                diff.forEach(item -> { });
            }
            assertThat(diff.summary().missingObjects()).isNotEmpty()
                    .allSatisfy(o -> assertThat(String.valueOf(o.changeset())).isEqualTo(node));
        }
    }

    @Test
    void objectWithTheWrongLengthOrContentFailsAtTheEnd() throws Exception {
        byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
        String oid = sha256(data);
        // the size in the pointer differs from the object
        Path repo = LfsFixture.pointerRepo(tmp, "r", LfsPointer.of(oid, 11, new TreeMap<>()));
        LfsObjectDir.of(RepoLayout.open(repo)).put(oid, new ByteArrayInputStream(data), -1, -1);
        try (Hg hg = Hg.open(repo)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThatThrownBy(() -> hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").copyTo(out))
                    .isInstanceOf(HgRepositoryException.class);
        }
        // different content of the same length
        Path repo2 = LfsFixture.pointerRepo(tmp, "r2", LfsPointer.of(oid, 10, new TreeMap<>()));
        LfsObjectDir dir2 = LfsObjectDir.of(RepoLayout.open(repo2));
        Files.createDirectories(dir2.path(oid).getParent());
        Files.write(dir2.path(oid), "9876543210".getBytes(StandardCharsets.UTF_8));
        try (Hg hg = Hg.open(repo2)) {
            assertThatThrownBy(() -> cat(hg)).isInstanceOf(HgRepositoryException.class);
        }
    }

    @Test
    void storedTextLongerThanOneMiBIsAnUnreadablePointerWithoutBeingGathered() throws Exception {
        byte[] huge = new byte[(1 << 20) + 1];
        Arrays.fill(huge, (byte) 'x');
        Path repo = LfsFixture.rawRepo(tmp, "r", huge);
        try (Hg hg = Hg.open(repo)) {
            assertThatThrownBy(() -> cat(hg)).isInstanceOfSatisfying(HgRepositoryException.class,
                    e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
            assertThatThrownBy(() -> hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath("a").size())
                    .isInstanceOf(HgRepositoryException.class);
        }
    }

    @Test
    void sizeOverSixtyThreeBitsIsUnreadable() throws Exception {
        byte[] text = ("version https://git-lfs.github.com/spec/v1\noid sha256:" + "a".repeat(64) + "\nsize 9223372036854775808\n")
                .getBytes(StandardCharsets.UTF_8);
        Path repo = LfsFixture.rawRepo(tmp, "r", text);
        try (Hg hg = Hg.open(repo)) {
            assertThatThrownBy(() -> cat(hg)).isInstanceOf(HgRepositoryException.class);
        }
    }
}
