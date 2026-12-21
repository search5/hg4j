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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.FilelogText;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Builds a repository for rename-chain tests (S11 H-8b). A real {@code hg init} creates an empty repository, then
 * {@link StoreWriter} writes a linear history of {@code n} revisions in a single transaction. Each revision adds one revision to
 * the current file, and every {@code every} revisions the file is renamed (the first revision of the new file carries the copy
 * metadata). Files start at {@code f0000000} and the number grows by one per rename; the tip has exactly one file. Following the
 * chain to its end passes through {@code n} file revisions, so an {@code n} above 100,000 gives a chain longer than a
 * 100,000-step limit. The history is written directly because producing the same input with {@code hg import} takes over 20
 * minutes for 100,000 revisions. Results are compared with the chain a real hg reports through {@code status -C}.
 */
public final class TraceChainStore {
    private TraceChainStore() {}

    public static String name(int k) {
        return String.format("f%07d", k);
    }

    /** Returns the number of renames in a repository built with the same {@code n} and {@code every}. */
    public static int renames(int n, int every) {
        return (n - 1) / every;
    }

    /** For measurement: {@code TraceChainStore <directory> <revision count> <rename interval>} builds {@code <directory>/repo} and prints the build time in milliseconds. */
    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        Path repo = build(Path.of(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]));
        System.out.println(repo + " built_ms=" + (System.nanoTime() - t0) / 1_000_000);
    }

    /** Builds the repository as {@code repo} under {@code root} and returns its path. */
    public static Path build(Path root, int n, int every) throws Exception {
        Path repo = root.resolve("repo");
        TestHg.Out o = TestHg.run(root, "init", repo.toString());
        if (o.rc() != 0) {
            throw new IllegalStateException(o.out());
        }
        try (Transaction tx = Transaction.open(RepoLayout.open(repo), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            int cur = 0;
            byte[] curNode = null;
            int curFileRev = -1;
            byte[] prevManifestNode = null;
            for (int i = 0; i < n; i++) {
                byte[] content = ("line " + i + "\n").getBytes(StandardCharsets.US_ASCII);
                List<byte[]> files = new ArrayList<>();
                int fp1;
                List<ExtraEntry> meta = List.of();
                if (i > 0 && i % every == 0) {
                    meta = List.of(new ExtraEntry("copy".getBytes(StandardCharsets.US_ASCII), name(cur).getBytes(StandardCharsets.US_ASCII)),
                            new ExtraEntry("copyrev".getBytes(StandardCharsets.US_ASCII),
                                    HexFormat.of().formatHex(curNode).getBytes(StandardCharsets.US_ASCII)));
                    files.add(name(cur).getBytes(StandardCharsets.US_ASCII));
                    cur++;
                    fp1 = -1;
                } else {
                    fp1 = curFileRev;
                }
                files.add(name(cur).getBytes(StandardCharsets.US_ASCII));
                String idx = "data/" + name(cur) + ".i";
                byte[] node = sw.addRevision(idx, FilelogText.build(meta, content), fp1, -1, i);
                curNode = node;
                curFileRev = sw.find(idx, node);
                byte[] mtext = ManifestCodec.serialize(List.of(new ManifestEntry(name(cur).getBytes(StandardCharsets.US_ASCII),
                        HexFormat.of().formatHex(node), "")));
                byte[] mnode = sw.addRevision("00manifest.i", mtext, i - 1, -1, i);
                ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), "t <t@x>".getBytes(StandardCharsets.UTF_8),
                        1_420_070_400L + i, 0, List.<ExtraEntry>of(), files, ("r" + i).getBytes(StandardCharsets.UTF_8));
                sw.addRevision("00changelog.i", ChangesetCodec.serialize(cd), i - 1, -1, i);
            }
            tx.commit();
        }
        return repo;
    }
}
