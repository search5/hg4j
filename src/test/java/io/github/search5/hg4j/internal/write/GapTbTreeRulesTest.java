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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.PathEntry;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.model.TreeEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Test gaps of 238.1: S11 TR-9 (hierarchy of byte paths), D-11 (rejecting storage of dangerous paths), M-4 (skipping without reading the body). */
class GapTbTreeRulesTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static List<TreeEntry> list(Hg h, NodeId rev) throws Exception {
        List<TreeEntry> out = new ArrayList<>();
        try (HgCursor<TreeEntry> c = h.tree().setRevision(rev).setUnlimitedDepth().call()) {
            c.forEach(out::add);
        }
        return out;
    }

    @Test
    void hierarchyOfMixedEncodingPathsAndReusingTheReturnedPath() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            // The directory name is non-UTF-8 bytes (E9) and the file name is UTF-8 é (C3 A9): interpretation of the whole path diverges from that of the parent
            byte[] one = "x\n".getBytes(StandardCharsets.US_ASCII);
            b.commit(Map.of("dé/Ã©", one, "dé/plain", one), -1, -1, 1);
            try (Hg h = Hg.open(b.root, options())) {
                NodeId tip = h.tip().call();
                List<TreeEntry> all = list(h, tip);
                assertThat(all).extracting(TreeEntry::depth).containsExactly(1, 2, 2);
                assertThat(all.get(0)).isInstanceOf(TreeEntry.Folder.class);
                for (TreeEntry e : all) {
                    if (e instanceof TreeEntry.Folder) {
                        List<String> under = new ArrayList<>();
                        try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setFolder(e.path()).call()) {
                            c.forEach(x -> under.add(x.path()));
                        }
                        assertThat(under).containsExactlyInAnyOrder(all.get(1).path(), all.get(2).path());
                    } else {
                        PathEntry found = h.manifest().setRevision(tip).setPath(e.path()).findOne();
                        assertThat(found).as(e.path()).isInstanceOf(PathEntry.File.class);
                    }
                }
            }
        } finally {
            b.cleanup();
        }
    }

    @Test
    void aDangerousPathInTheRevisionRefusesEveryArchiveKindAndLeavesNothing() throws Exception {
        for (String bad : new String[] {".hg/hgrc", "d/.hg/z", ".HG./y"}) {
            RepoBuilder b = new RepoBuilder();
            Path out = Files.createTempDirectory(b.root.getParent(), "gaptb");
            try {
                b.commit(Map.of("ok", new byte[] {'o'}, bad, new byte[] {'x'}), -1, -1, 1);
                try (Hg h = Hg.open(b.root, options())) {
                    NodeId tip = h.tip().call();
                    for (String name : new String[] {"a.tar", "a.zip", "a.tgz", "dir"}) {
                        var cmd = h.archive().setRevision(new RevisionSelector.Any(tip.toString())).setDestination(out.resolve(name));
                        if (name.equals("dir")) {
                            cmd.setFormat(io.github.search5.hg4j.query.ArchiveFormat.FILES);
                        }
                        assertThatThrownBy(cmd::call).as(bad + " " + name)
                                .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.PATH));
                        try (var left = Files.list(out)) {
                            assertThat(left.toList()).as(bad + " " + name).isEmpty();
                        }
                    }
                }
            } finally {
                b.cleanup();
            }
        }
    }

    @Test
    void historyPagingDoesNotDecodeTheChangesetsItSkips() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            for (int i = 0; i < 6; i++) {
                b.commitRaw(Map.of("f", ("v" + i + "\n").getBytes(StandardCharsets.US_ASCII)), i - 1, -1, i + 1,
                        "t".getBytes(StandardCharsets.US_ASCII), ("marker-" + i).getBytes(StandardCharsets.US_ASCII), List.of());
            }
            // Corrupt the first byte of the changelog body (the chunk in .d) of revisions 2 and 3 into an unknown compression format
            Path data = b.root.resolve(".hg/store/00changelog.d");
            java.nio.ByteBuffer index = java.nio.ByteBuffer.wrap(Files.readAllBytes(b.root.resolve(".hg/store/00changelog.i")));
            byte[] raw = Files.readAllBytes(data);
            for (int rev : new int[] {2, 3}) {
                raw[(int) (index.getLong(rev * 64) >>> 16)] = 0x07;
            }
            Files.write(data, raw);
            try (Hg h = Hg.open(b.root, options())) {
                NodeId tip = h.tip().call();
                List<String> got = new ArrayList<>();
                try (HgCursor<Changeset> c = h.log().setStart(tip).setSkip(4).setMaxCount(2).call()) {
                    c.forEach(x -> got.add(x.description()));
                }
                assertThat(got).containsExactly("marker-1", "marker-0");
                try (HgCursor<Changeset> c = h.log().setStart(tip).setMaxCount(2).call()) {
                    got.clear();
                    c.forEach(x -> got.add(x.description()));
                }
                assertThat(got).containsExactly("marker-5", "marker-4");
                assertThatThrownBy(() -> {
                    try (HgCursor<Changeset> c = h.log().setStart(tip).setSkip(2).setMaxCount(1).call()) {
                        c.forEach(x -> { });
                    }
                }).as("망가뜨린 개정은 실제로 읽지 못한다").isInstanceOf(Exception.class);
            }
        } finally {
            b.cleanup();
        }
    }
}
