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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.model.LfsObjectRef;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 L-15: LFS objects that a merge needs but that are missing are all reported (path, oid, size) instead of stopping at the first. Graft also reports the blocked
 * source changesets and the ones not processed, and leaves the repository unchanged (G-7).
 */
class MergeLfsMissingTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String text(String a, String b) {
        return "1\n" + a + "\n3\n4\n5\n6\n" + b + "\n8\n";
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.ISO_8859_1)));
    }

    private static String commit(Hg hg, String parent, String msg, String p, String pText, String q, String qText) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(NodeId.fromHex(parent))).setUser(USER)
                .setMessage(msg).setDate(WHEN)
                .addChange(new FileChange.Put(p, FileContent.of(pText.getBytes(StandardCharsets.ISO_8859_1)), null))
                .addChange(new FileChange.Put(q, FileContent.of(qText.getBytes(StandardCharsets.ISO_8859_1)), null)).call().node().toHex();
    }

    private static void removeObjects(Path dir) throws Exception {
        Path objects = dir.resolve(".hg/store/lfs/objects");
        try (var walk = Files.walk(objects)) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                Files.delete(f);
            }
        }
    }

    /**
     * ours and theirs diverge from base. ours edits line 2 of p.bin and q.bin; theirs edits only line 7 of p.bin (q.bin stays as in base), so p.bin needs a 3-way line merge.
     * theirs2 is a revision on top of theirs that also edits line 7 of q.bin. All objects are deleted.
     */
    private record Repo(Path dir, String base, String ours, String theirs, String theirs2) {}

    private static Repo make(Path work) throws Exception {
        Path dir = work.resolve("r");
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
        try (Hg hg = Hg.open(dir, options())) {
            String base = commit(hg, null, "base", "p.bin", text("2", "7"), "q.bin", text("2", "7"));
            String ours = commit(hg, base, "ours", "p.bin", text("O", "7"), "q.bin", text("O", "7"));
            String theirs = commit(hg, base, "theirs", "p.bin", text("2", "T"), "q.bin", text("2", "7"));
            String theirs2 = commit(hg, theirs, "theirs2", "p.bin", text("2", "T"), "q.bin", text("2", "U"));
            removeObjects(dir);
            return new Repo(dir, base, ours, theirs, theirs2);
        }
    }

    @Test
    void 병합은_필요한_객체를_모두_알린다() throws Exception {
        Path work = SafeFiles.newTempDir("mlm");
        try {
            Repo r = make(work);
            try (Hg hg = Hg.open(r.dir(), options())) {
                assertThatThrownBy(() -> hg.merge().setP1(NodeId.fromHex(r.ours())).setP2(NodeId.fromHex(r.theirs2())).setUser(USER).setMessage("m")
                        .setDate(WHEN).call()).isInstanceOfSatisfying(HgLookupException.class, e -> {
                            assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING);
                            TreeSet<String> got = new TreeSet<>();
                            for (LfsObjectRef o : e.missingObjects()) {
                                got.add(o.path() + " " + o.oid() + " " + o.size());
                            }
                            TreeSet<String> want = new TreeSet<>();
                            try {
                                for (String p : List.of("p.bin", "q.bin")) {
                                    for (String body : List.of(text("2", "7"), text("O", "7"), p.equals("p.bin") ? text("2", "T") : text("2", "U"))) {
                                        want.add(p + " " + sha256(body) + " " + body.length());
                                    }
                                }
                            } catch (Exception x) {
                                throw new IllegalStateException(x);
                            }
                            assertThat(got).as("필요한 객체 전부(경로, oid, 크기)").isEqualTo(want);
                            // one changeset is reported for the object it points to (S09 L-59)
                            assertThat(e.missingObjects()).allSatisfy(o -> assertThat(String.valueOf(o.changeset()))
                                    .isIn(r.base(), r.ours(), r.theirs2()));
                        });
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S13 L-11: an object present only in the user cache is not seen by any operation: no object appears in the repository and the cache stays as it was. */
    @Test
    void aUserCacheObjectIsNotSeenByAnyMergingOperation() throws Exception {
        Path work = SafeFiles.newTempDir("mlm");
        try {
            Repo r = make(work);
            Path cache = work.resolve("usercache");
            for (String body : List.of(text("2", "7"), text("O", "7"), text("2", "T"), text("2", "U"))) {
                Files.createDirectories(cache);
                Files.writeString(cache.resolve(sha256(body)), body, StandardCharsets.ISO_8859_1);
            }
            Files.writeString(r.dir().resolve(".hg/hgrc"), "[lfs]\nusercache = " + cache + "\n[experimental]\nlfs.disableusercache = false\n",
                    java.nio.file.StandardOpenOption.APPEND);
            long before = count(cache);
            NodeId ours = NodeId.fromHex(r.ours());
            NodeId theirs = NodeId.fromHex(r.theirs2());
            try (Hg hg = Hg.open(r.dir(), options())) {
                org.assertj.core.api.ThrowableAssert.ThrowingCallable[] calls = {
                    () -> hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").call(),
                    () -> hg.merge().setP1(ours).setP2(theirs).setUser(USER).setMessage("m").setDryRun(true).call(),
                    () -> hg.squash().setP1(ours).setP2(theirs).setUser(USER).setMessage("s").call(),
                    () -> hg.treeMerge().setOurs(ours).setTheirs(theirs).call()};
                for (var call : calls) {
                    assertThatThrownBy(call).isInstanceOfSatisfying(HgLookupException.class,
                            e -> assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING));
                }
            }
            assertThat(count(r.dir().resolve(".hg/store/lfs/objects"))).isZero();
            assertThat(count(cache)).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static long count(Path dir) throws Exception {
        try (var walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void graft_는_막힌_원본과_처리하지_않은_원본을_함께_알린다() throws Exception {
        Path work = SafeFiles.newTempDir("mlm");
        try {
            Repo r = make(work);
            String before = MergePublicApiTest.hg(r.dir(), "log", "-T", "{node}\n", "--hidden");
            try (Hg hg = Hg.open(r.dir(), options())) {
                assertThatThrownBy(() -> hg.graft().setDestination(NodeId.fromHex(r.ours()))
                        .setSources(List.of(NodeId.fromHex(r.theirs()), NodeId.fromHex(r.theirs2()))).call())
                                .isInstanceOfSatisfying(HgLookupException.class, e -> {
                                    assertThat(e.kind()).isEqualTo(HgErrorKind.LFS_MISSING);
                                    assertThat(e.blockedSource()).isEqualTo(NodeId.fromHex(r.theirs()));
                                    assertThat(e.unprocessedSources()).containsExactly(NodeId.fromHex(r.theirs2()));
                                    assertThat(e.missingObjects()).extracting(LfsObjectRef::path).contains("p.bin").doesNotContain("q.bin");
                                    assertThat(e.missingObjects()).hasSize(3);
                                    assertThat(e.missingObjects()).extracting(o -> String.valueOf(o.changeset()))
                                            .containsExactlyInAnyOrder(r.base(), r.ours(), r.theirs());
                                });
            }
            assertThat(MergePublicApiTest.hg(r.dir(), "log", "-T", "{node}\n", "--hidden")).as("저장소 불변").isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
