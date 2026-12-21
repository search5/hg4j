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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S10 B-95: runs phase moves and bookmark operations under {@code -Xmx256m} on a synthetic repository with one million
 * changesets, one hundred thousand bookmarks, and an {@code obsstore} of one million markers (one per changeset). Requires
 * {@code hg} for {@code hg init}; tagged {@code heavy}.
 * <p>
 * The test checks that the implementation keeps only arrays and bit sets indexed by revision number rather than allocating an
 * object per revision.
 */
@Tag("heavy")
class S10WriteHeavyTest {
    private static final int N = 1_000_000;
    private static final int MARKS = 100_000;

    @Test
    void million_changesets_hundred_thousand_bookmarks_million_markers() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = SafeFiles.newTempDir("s10heavy");
        try {
            Path repo = root.resolve("r");
            assertThat(TestHg.run(root, "init", repo.toString()).rc()).isEqualTo(0);
            Path store = repo.resolve(".hg/store");
            byte[][] sample = new byte[MARKS][];
            byte[] zero = new byte[20];
            byte[] prev = zero;
            try (OutputStream ix = new BufferedOutputStream(Files.newOutputStream(store.resolve("00changelog.i")), 1 << 20);
                    OutputStream dx = new BufferedOutputStream(Files.newOutputStream(store.resolve("00changelog.d")), 1 << 20);
                    OutputStream ob = new BufferedOutputStream(Files.newOutputStream(store.resolve("obsstore")), 1 << 20)) {
                ob.write(1);
                long pos = 0;
                for (int rev = 0; rev < N; rev++) {
                    byte[] text = ("r" + rev + "\n").getBytes(StandardCharsets.US_ASCII);
                    byte[] node = NodeHash.of(rev > 0 ? prev : zero, zero, text);
                    ByteBuffer e = ByteBuffer.allocate(64);
                    e.putLong(pos << 16);
                    e.putInt(text.length + 1).putInt(text.length).putInt(rev).putInt(rev).putInt(rev - 1).putInt(-1);
                    e.put(node);
                    byte[] entry = e.array();
                    if (rev == 0) {
                        ByteBuffer.wrap(entry).putInt(0, (2 << 16) | 1);
                    }
                    ix.write(entry);
                    dx.write('u');
                    dx.write(text);
                    pos += text.length + 1;
                    if (rev % (N / MARKS) == 0) {
                        sample[rev / (N / MARKS)] = node;
                    }
                    // version 1 marker without successors (39 bytes) that prunes this node
                    ByteBuffer m = ByteBuffer.allocate(39);
                    m.putInt(39).putDouble(5.0).putShort((short) 0).putShort((short) 0).put((byte) 0).put((byte) 3).put((byte) 0).put(node);
                    ob.write(m.array());
                    prev = node;
                }
            }
            HexFormat hex = HexFormat.of();
            try (OutputStream bm = new BufferedOutputStream(Files.newOutputStream(repo.resolve(".hg/bookmarks")), 1 << 20)) {
                for (int i = 0; i < MARKS; i++) {
                    bm.write((hex.formatHex(sample[i]) + " mark/" + String.format("%06d", i) + "\n").getBytes(StandardCharsets.US_ASCII));
                }
            }
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            byte[] mid = sample[MARKS / 2];
            // phase: raise everything from the middle revision to the tip (500,000 revisions) to draft, then lower the part
            // up to the three-quarter bookmark back to public
            PhaseWriter.Result up = PhaseWriter.move(open, null, 0, true, List.of(mid), 1, true);
            assertThat(up.changed()).isEqualTo(N - (N / 2));
            PhaseWriter.Result down = PhaseWriter.move(open, null, 0, true, List.of(sample[MARKS * 3 / 4]), 0, false);
            assertThat(down.changed()).isEqualTo(N * 3 / 4 + 1 - N / 2);
            assertThat(Files.readString(store.resolve("phaseroots")).lines().count()).isEqualTo(1);
            // bookmark: place, rename and delete among the 100,000 existing bookmarks
            BookmarkWriter.place(open, null, 0, true, "new/mark".getBytes(StandardCharsets.UTF_8), sample[7], true);
            BookmarkWriter.rename(open, null, 0, "new/mark".getBytes(StandardCharsets.UTF_8), "renamed/mark".getBytes(StandardCharsets.UTF_8),
                    true);
            BookmarkWriter.delete(open, null, 0, List.of("mark/000042".getBytes(StandardCharsets.UTF_8)));
            assertThat(Files.readString(repo.resolve(".hg/bookmarks")).lines().count()).isEqualTo(MARKS);
            RepoState st = RepoState.of(open);
            assertThat(st.count()).isEqualTo(N);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
