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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.FilelogText;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Rollback;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/** Adds one commit on top of several layouts of the recorded repositories (S01 repos2) and confirms with real hg verify (layout-append). */
class LayoutAppendTest {
    /** A commit that adds one new file on top of the recorded repository's tip (new filelog, new manifest revision, new changeset). */
    static int appendCommit(RepoLayout layout, String file, String content) throws Exception {
        return appendCommit(layout, file, content, 0);
    }

    /** Reads the repository state (tip, manifest) after acquiring the lock (A-19). */
    static int appendCommit(RepoLayout layout, String file, String content, long waitMillis) throws Exception {
        Path store = layout.storeDir();
        try (Transaction tx = Transaction.open(layout, "commit", List.of(), waitMillis)) {
            Revlog cl = Revlog.open(store.resolve("00changelog.i"), store.resolve("00changelog.d"));
            Revlog mf = Revlog.open(store.resolve("00manifest.i"), store.resolve("00manifest.d"));
            int tip = cl.count() - 1;
            List<ManifestEntry> entries = new ArrayList<>();
            int mrev = -1;
            if (tip >= 0) {
                ChangesetData tipData = ChangesetCodec.parse(cl.rawText(tip));
                mrev = mf.find(HexFormat.of().parseHex(tipData.manifest()));
                entries.addAll(ManifestCodec.parse(mf.rawText(mrev)));
            }
            StoreWriter sw = new StoreWriter(tx);
            int link = sw.count("00changelog.i");
            byte[] fnode = sw.addRevision("data/" + file + ".i", FilelogText.build(List.of(), content.getBytes(StandardCharsets.UTF_8)), -1, -1, link);
            entries.add(new ManifestEntry(file.getBytes(StandardCharsets.UTF_8), HexFormat.of().formatHex(fnode), ""));
            entries.sort((a, b) -> java.util.Arrays.compareUnsigned(a.path(), b.path()));
            byte[] mnode = sw.addRevision("00manifest.i", ManifestCodec.serialize(entries), mrev, -1, link);
            ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), "t <t@e>".getBytes(StandardCharsets.UTF_8),
                    1_700_000_000L, 0, List.<ExtraEntry>of(), List.of(file.getBytes(StandardCharsets.UTF_8)),
                    "added".getBytes(StandardCharsets.UTF_8));
            sw.addRevision("00changelog.i", ChangesetCodec.serialize(cd), tip, -1, link);
            tx.commit();
            return link;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"nofncache-S", "nostore-S", "v0-S", "norequires-S", "nofncache-R", "nostore-R", "v0-R", "norequires-R", "nodemap-S", "nodemap-R", "chain-a-S", "dirstate1-S", "largefiles-S"})
    void appendThenVerifyThenRollback(String name) throws Exception {
        assumeTrue(TestHg.available());
        Path all = TestRepos.s01Repos2();
        Path repo = all.resolve(name);
        try {
            TestHg.Out before = TestHg.run(repo, "verify");
            assumeTrue(before.rc() == 0, "정답 저장소가 verify 를 통과하지 못함: " + before.out());
            RepoLayout layout = RepoLayout.open(repo);
            int n = Revlog.open(layout.storeDir().resolve("00changelog.i"), layout.storeDir().resolve("00changelog.d")).count();
            appendCommit(layout, "added-by-hg4j.txt", "new content\n");
            TestHg.Out v = TestHg.run(repo, "verify");
            assertThat(v.rc()).as(name + "\n" + v.out()).isEqualTo(0);
            assertThat(TestHg.run(repo, "cat", "-r", Integer.toString(n), "added-by-hg4j.txt").out()).isEqualTo("new content\n");
            Rollback.Result r = Rollback.rollback(layout, 0, false);
            assertThat(r.applied()).isTrue();
            TestHg.Out after = TestHg.run(repo, "verify");
            assertThat(after.rc()).as(name + "\n" + after.out()).isEqualTo(0);
            assertThat(TestHg.run(repo, "log", "-T", "{rev}\n").out().lines().count()).isEqualTo(n);
        } finally {
            SafeFiles.deleteTree(all);
        }
    }

    @Test
    void hardLinkedCloneKeepsTheOtherRepositoryBytes() throws Exception {
        assumeTrue(TestHg.available());
        Path all = TestRepos.s01Repos2();
        Path src = all.resolve("chain-a-S");
        Path dst = all.resolve("clone-copy");
        try {
            TestHg.Out c = TestHg.run(all, "clone", "-U", "chain-a-S", "clone-copy");
            assumeTrue(c.rc() == 0, c.out());
            List<Path> shared = new ArrayList<>();
            try (var s = Files.walk(src.resolve(".hg/store"))) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (Files.isRegularFile(p) && (int) Files.getAttribute(p, "unix:nlink") > 1) {
                        shared.add(src.resolve(".hg/store").relativize(p));
                    }
                }
            }
            assertThat(shared).as("hg clone 이 하드 링크를 만들었다").isNotEmpty();
            java.util.Map<Path, byte[]> keep = new java.util.HashMap<>();
            for (Path rel : shared) {
                keep.put(rel, Files.readAllBytes(src.resolve(".hg/store").resolve(rel)));
            }
            appendCommit(RepoLayout.open(dst), "added-by-hg4j.txt", "new\n");
            for (var e : keep.entrySet()) {
                assertThat(Files.readAllBytes(src.resolve(".hg/store").resolve(e.getKey()))).as(e.getKey().toString()).isEqualTo(e.getValue());
            }
            assertThat(TestHg.run(src, "verify").rc()).isEqualTo(0);
            assertThat(TestHg.run(dst, "verify").rc()).isEqualTo(0);
            Rollback.rollback(RepoLayout.open(dst), 0, false);
            for (var e : keep.entrySet()) {
                assertThat(Files.readAllBytes(src.resolve(".hg/store").resolve(e.getKey()))).as("rollback " + e.getKey()).isEqualTo(e.getValue());
            }
            assertThat(TestHg.run(src, "verify").rc()).isEqualTo(0);
            assertThat(TestHg.run(dst, "verify").rc()).isEqualTo(0);
        } finally {
            SafeFiles.deleteTree(all);
        }
    }
}
