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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.ConflictedFile;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 G-16 to G-19: cat, archive, fork, pull, commit and merge on a repository whose largefiles standin is an LFS revision. */
class LfsStandinHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String BIG = "the large content\n";

    private Path work;
    private Path src;
    private String rc;
    private String node;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static String sha1(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static Path lfsObject(Path repo, String standinText) throws Exception {
        String oid = sha256(standinText);
        return repo.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
    }

    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("lfsstandin");
        rc = "[extensions]\nlfs=\nlargefiles=\n[lfs]\ntrack=all()\nusercache=" + work.resolve("lfscache")
                + "\n[largefiles]\nusercache=" + work.resolve("largecache") + "\npatterns=*.big\n";
        src = work.resolve("src");
        hg(work, "init", "src");
        Files.writeString(src.resolve(".hg/hgrc"), rc);
        Files.writeString(src.resolve("a.big"), BIG);
        hg(src, "add", "--large", "a.big");
        hg(src, "commit", "-m", "one");
        node = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().strip();
        assertThat(Files.readString(lfsObject(src, sha1(BIG) + "\n"))).isEqualTo(sha1(BIG) + "\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static String cat(Path repo, String rev, String path) throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            return new String(hg.cat().setRevision(NodeId.fromHex(rev)).setPath(path).call(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void catAndArchiveReadTheValueFromTheLfsObject() throws Exception {
        assertThat(cat(src, node, "a.big")).isEqualTo(BIG);
        assertThat(cat(src, node, ".hglf/a.big")).isEqualTo(sha1(BIG) + "\n");
        try (Hg hg = Hg.open(src, options())) {
            hg.archive().setRevision(NodeId.fromHex(node)).setFormat(ArchiveFormat.FILES).setDestination(work.resolve("out")).call();
        }
        assertThat(Files.readString(work.resolve("out/a.big"))).isEqualTo(BIG);
        Files.delete(lfsObject(src, sha1(BIG) + "\n"));
        assertThatThrownBy(() -> cat(src, node, "a.big")).hasMessageContaining("a.big");
        try (Hg hg = Hg.open(src, options())) {
            assertThatThrownBy(() -> hg.archive().setRevision(NodeId.fromHex(node)).setFormat(ArchiveFormat.FILES)
                    .setDestination(work.resolve("out2")).call()).hasMessageContaining("a.big");
        }
        assertThat(Files.exists(work.resolve("out2/a.big"))).isFalse();
    }

    @Test
    void forkCarriesBothObjectsAndListsAMissingStandinObject() throws Exception {
        try (Hg hg = Hg.open(src, options())) {
            assertThat(hg.fork().setDestination(work.resolve("f1")).call().unfetchedObjects()).isEmpty();
        }
        assertThat(Files.readString(work.resolve("f1/.hg/largefiles").resolve(sha1(BIG)))).isEqualTo(BIG);
        assertThat(Files.exists(lfsObject(work.resolve("f1"), sha1(BIG) + "\n"))).isTrue();
        Files.delete(lfsObject(src, sha1(BIG) + "\n"));
        try (Hg hg = Hg.open(src, options())) {
            assertThat(hg.fork().setDestination(work.resolve("f2")).call().unfetchedObjects()).hasSize(1);
        }
    }

    @Test
    void pullCarriesBothObjects() throws Exception {
        hg(work, "init", "dst");
        Path dst = work.resolve("dst");
        Files.writeString(dst.resolve(".hg/hgrc"), rc);
        try (Hg hg = Hg.open(dst, options())) {
            assertThat(hg.pull().setSource(src.toString()).call().newNodes()).hasSize(1);
        }
        assertThat(Files.exists(lfsObject(dst, sha1(BIG) + "\n"))).isTrue();
        assertThat(Files.exists(dst.resolve(".hg/largefiles").resolve(sha1(BIG)))).isTrue();
        assertThat(cat(dst, node, "a.big")).isEqualTo(BIG);
    }

    @Test
    void aMemoryCommitMakesTheStandinAnLfsRevisionAndMergesConflictAsLargefiles() throws Exception {
        String ours;
        String theirs;
        String added;
        try (Hg hg = Hg.open(src, options())) {
            ours = commit(hg, node, "a.big", "ours\n");
            theirs = commit(hg, node, "a.big", "theirs\n");
            added = commit(hg, node, "n.big", "another\n");
            MergeOutcome clean = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(added)).setUser(USER).setMessage("m")
                    .setDate(WHEN).call();
            assertThat(clean).isNotInstanceOf(MergeOutcome.Conflicted.class);
            MergeOutcome out = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(USER).setMessage("m")
                    .setDate(WHEN).call();
            assertThat(out).isInstanceOf(MergeOutcome.Conflicted.class);
            assertThat(((MergeOutcome.Conflicted) out).files()).extracting(ConflictedFile::kind)
                    .containsExactly(ConflictedFile.Kind.LARGE);
        }
        assertThat(Files.exists(lfsObject(src, sha1("another\n") + "\n"))).isTrue();
        assertThat(TestHg.run(src, "debugdata", ".hglf/n.big", "0").out()).startsWith("version https://git-lfs");
        assertThat(TestHg.run(src, "cat", "-r", added, "n.big").out()).isEqualTo("another\n");
        assertThat(cat(src, added, "n.big")).isEqualTo("another\n");
        hg(src, "verify", "-q");
        try (Stream<Path> s = Files.list(src.resolve(".hg"))) {
            assertThat(s.map(p -> p.getFileName().toString())).doesNotContain("journal");
        }
    }

    @Test
    void aLinkStandinIsCatAsItsObjectAndArchivedAsALinkToIt() throws Exception {
        String linked;
        String gone;
        try (Hg hg = Hg.open(src, options())) {
            linked = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(node))).setUser(USER).setMessage("l").setDate(WHEN)
                    .addChange(new FileChange.Put("l.big", FileContent.of("a.big".getBytes(StandardCharsets.UTF_8)),
                            io.github.search5.hg4j.write.FileMode.SYMLINK))
                    .call().node().toHex();
            gone = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(linked))).setUser(USER).setMessage("d").setDate(WHEN)
                    .addChange(new FileChange.Delete("a.big")).call().node().toHex();
            hg.archive().setRevision(NodeId.fromHex(linked)).setFormat(ArchiveFormat.FILES).setDestination(work.resolve("lout")).call();
        }
        assertThat(TestHg.run(src, "manifest", "-v", "-r", linked).out()).contains("@ .hglf/l.big");
        assertThat(cat(src, linked, "l.big")).isEqualTo("a.big");
        assertThat(Files.isSymbolicLink(work.resolve("lout/l.big"))).isTrue();
        assertThat(Files.readSymbolicLink(work.resolve("lout/l.big")).toString()).isEqualTo("a.big");
        assertThatThrownBy(() -> cat(src, gone, "a.big")).hasMessageContaining("no such file");
        assertThat(TestHg.run(src, "log", "-r", gone, "-T", "{files}").out()).isEqualTo(".hglf/a.big");
    }

    private static String commit(Hg hg, String parent, String path, String text) throws Exception {
        return hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER).setMessage(text).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null)).call()
                .node().toHex();
    }
}
