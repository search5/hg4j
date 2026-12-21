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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.SecretObjects;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Repository-level rules of the FIX-P specification corrections. */
class FixPRulesTest {
    @TempDir
    Path tmp;

    private Path repo(String name) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path r = Files.createDirectories(tmp.resolve(name));
        hg(r, "init");
        return r;
    }

    private static void hg(Path r, String... args) throws Exception {
        var out = TestHg.run(r, args);
        assertThat(out.rc()).as(String.join(" ", args) + ": " + out).isZero();
    }

    private static void commit(Path r, String file, String text, String... extra) throws Exception {
        Path f = r.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
        java.util.List<String> a = new java.util.ArrayList<>(java.util.List.of(extra));
        a.addAll(java.util.List.of("commit", "-A", "-q", "-u", "t", "-d", "0 0", "-m", file));
        hg(r, a.toArray(String[]::new));
    }

    @Test
    void anUnreadableRepositoryConfigFailsTheOpenInsteadOfVanishing() throws Exception {
        Path r = repo("cfg");
        Path rc = r.resolve(".hg/hgrc");
        Files.deleteIfExists(rc);
        Files.createDirectory(rc);
        assertThatThrownBy(() -> Hg.open(r)).hasMessageContaining("cannot read the repository config file");
        Files.delete(rc);
        Files.writeString(rc, "[web]\ndeny_push = *\n");
        Files.setPosixFilePermissions(rc, PosixFilePermissions.fromString("---------"));
        assumeThat(Files.isReadable(rc)).isFalse();
        assertThatThrownBy(() -> Hg.open(r)).hasMessageContaining("cannot read the repository config file");
        Files.setPosixFilePermissions(rc, PosixFilePermissions.fromString("rw-------"));
        Files.delete(rc);
        Hg.open(r).close();
    }

    @Test
    void historyPathsAreNormalisedLikeTheCommandLineButDotDotStaysRefused() throws Exception {
        Path r = repo("paths");
        commit(r, "dir/a.txt", "a\n");
        var tip = io.github.search5.hg4j.NodeId.fromHex(TestHg.run(r, "log", "-r", "tip", "-T", "{node}").out().strip());
        try (Hg h = Hg.open(r)) {
            for (String p : new String[] {"dir/a.txt", "./dir/a.txt", "dir//a.txt", "dir/./a.txt", "dir/a.txt/"}) {
                assertThat(h.annotate().setRevision(tip).setPath(p).call()).as(p).isNotNull();
            }
            for (String p : new String[] {"dir/../dir/a.txt", "/dir/a.txt", "./.."}) {
                assertThatThrownBy(() -> h.annotate().setRevision(tip).setPath(p).call()).as(p).isInstanceOf(Exception.class);
            }
        }
    }

    private static String oid(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void lfsObjectsOnlySecretChangesetsPointAtAreHidden() throws Exception {
        Path r = repo("secret");
        Files.writeString(r.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\ntrack=all()\n[experimental]\nlfs.disableusercache=true\n");
        commit(r, "pub", "public body\n");
        commit(r, "shared", "shared body\n");
        commit(r, "sec", "secret body\n", "--config", "phases.new-commit=secret");
        commit(r, "sec2", "shared body\n", "--config", "phases.new-commit=secret");
        {
            OpenRepo o = OpenRepo.open(r, io.github.search5.hg4j.HgEnvironment.builder().build());
            SecretObjects s = SecretObjects.lfs(o);
            assertThat(s.hidden(oid("secret body\n"))).isTrue();
            assertThat(s.hidden(oid("shared body\n"))).isFalse();
            assertThat(s.hidden(oid("public body\n"))).isFalse();
            assertThat(s.hidden(oid("only uploaded\n"))).isFalse();
        }
    }

    @Test
    void rollingBackAnUndoKeepsABookmarksFileOlderThanTheTransaction() throws Exception {
        Path r = repo("undo");
        commit(r, "a", "a\n");
        hg(r, "bookmark", "first");
        Path marks = r.resolve(".hg/bookmarks");
        assertThat(marks).exists();
        // The shape of applying an undo written by share to the original: the entry says "bookmarks did not exist" but the file is older than the transaction
        Files.setLastModifiedTime(marks, FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));
        try (Hg h = Hg.open(r)) {
            h.rollback().call();
        }
        assertThat(marks).exists();
    }

    @Test
    void largeInputsHaveDefaultUpperBounds() {
        var d = io.github.search5.hg4j.HgLimits.builder().build();
        assertThat(d.uploadObjectMaxBytes()).isEqualTo(8L << 30);
        assertThat(d.inflatedMaxBytes()).isEqualTo(32L << 30);
        var off = io.github.search5.hg4j.HgLimits.builder().uploadObjectMaxBytes(null).inflatedMaxBytes(null).build();
        assertThat(off.uploadObjectMaxBytes()).isNull();
        assertThat(off.inflatedMaxBytes()).isNull();
        // S09 L-34b: zero or negative values are rejected when the configuration is built (null means "no limit")
        for (long bad : new long[] {0, -1}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> io.github.search5.hg4j.HgLimits.builder().uploadObjectMaxBytes(bad).build())
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void wireBookmarkNamesThatReadAsRevisions() {
        for (String bad : new String[] {"a:b", "tip", ".", "null", "5", "-1", "007"}) {
            assertThat(io.github.search5.hg4j.internal.write.BookmarkWriter.readsAsRevision(bad)).as(bad).isTrue();
        }
        for (String ok : new String[] {"1.5", "0x1", "Tip", "v1", "@"}) {
            assertThat(io.github.search5.hg4j.internal.write.BookmarkWriter.readsAsRevision(ok)).as(ok).isFalse();
        }
    }

    /** S02 A-36a: the store's LFS object directories and objects inherit the permissions of the store directory. */
    @Test
    void lfsObjectsFollowTheStorePermissions() throws Exception {
        Path r = repo("mode");
        Path store = r.resolve(".hg/store");
        Files.setPosixFilePermissions(store, PosixFilePermissions.fromString("rwxrwx---"));
        byte[] body = "shared object\n".getBytes(StandardCharsets.UTF_8);
        var dir = io.github.search5.hg4j.internal.lfs.LfsObjectDir.of(io.github.search5.hg4j.internal.store.RepoLayout.open(r));
        String id = oid("shared object\n");
        dir.put(id, new java.io.ByteArrayInputStream(body), body.length, -1);
        Path file = dir.path(id);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-rw----");
        for (Path p = file.getParent(); !p.equals(store); p = p.getParent()) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(p))).as(p.toString()).isEqualTo("rwxrwx---");
        }
    }

    /** S16 M-10: an unknown syntax name keeps the previous syntax and emits no warning (real hg 7.2 does not warn either). */
    @Test
    void anUnknownSyntaxNameInAPatternFileKeepsThePreviousSyntaxSilently() throws Exception {
        Files.writeString(tmp.resolve("pats"), "syntax: glob\nsyntax: relglob\n*.c\n");
        java.util.List<String> warnings = new java.util.ArrayList<>();
        var m = io.github.search5.hg4j.internal.common.FilePatterns.pathArguments(tmp, java.util.List.of("include:pats"), null, warnings::add);
        assertThat(m.matches("a.c".getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(warnings).isEmpty();
    }
}
