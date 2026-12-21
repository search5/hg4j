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

import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Synthetic repositories for deadline and cancellation tests (written in one transaction with {@link StoreWriter} into an empty repository
 * created by real hg; the way of building is the same as {@link TraceChainStore}). Every file name is {@link #BIG} or {@code f0..f19}.
 */
public final class DeadlineRepos {
    private DeadlineRepos() {}

    public static final String BIG = "big.txt";

    private static byte[] bigText(int lines, int rev, int every) {
        StringBuilder sb = new StringBuilder(lines * 40);
        for (int i = 0; i < lines; i++) {
            sb.append("line ").append(i);
            if (every > 0 && i % every == 0) {
                sb.append(" edited in ").append(rev);
            }
            sb.append(" abcdefghijklmnopqrstuvwxyz\n");
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * One file ({@link #BIG}, {@code lines} lines) with {@code revs} revisions: each revision changes a single line, so the stored delta is tiny (the chain grows long).
     */
    public static Path longChain(int revs, int lines) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        byte[][] text = {bigText(lines, 0, 0)};
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            rb.commitIn(sw, Map.of(BIG, text[0]), -1, -1, 1_420_070_400L);
            for (int i = 1; i < revs; i++) {
                // A text with the content of one line changed (the length stays similar)
                String s = new String(text[0], StandardCharsets.US_ASCII);
                int at = (i * 37) % lines;
                int from = 0;
                for (int k = 0; k < at; k++) {
                    from = s.indexOf('\n', from) + 1;
                }
                int to = s.indexOf('\n', from);
                s = s.substring(0, from) + "line " + at + " rev " + i + " abcdefghijklmnopqrstuvwxyz" + s.substring(to);
                text[0] = s.getBytes(StandardCharsets.US_ASCII);
                rb.commitIn(sw, Map.of(BIG, text[0]), i - 1, -1, 1_420_070_400L + i);
            }
            tx.commit();
        }
        return rb.root;
    }

    /**
     * One file ({@link #BIG}, {@code lines} lines) with {@code revs} revisions: revision 0 is as is, and revision k (k at least 1) changes one line in every
     * {@code every} lines to hold the revision number (two consecutive revisions differ by {@code 1/every} of the lines; for measuring the cost of diff, cat and annotate on a large file).
     */
    public static Path bigFile(int lines, int revs, int every) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            rb.commitIn(sw, Map.of(BIG, bigText(lines, 0, 0)), -1, -1, 1_420_070_400L);
            for (int k = 1; k < revs; k++) {
                rb.commitIn(sw, Map.of(BIG, bigText(lines, k, every)), k - 1, -1, 1_420_070_400L + k);
            }
            tx.commit();
        }
        return rb.root;
    }

    /** Two revisions of one file ({@link #BIG}, {@code lines} lines): the second changes one line in every {@code every} lines (a single-file diff with very many hunks). */
    public static Path bigDiff(int lines, int every) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            rb.commitIn(sw, Map.of(BIG, bigText(lines, 0, 0)), -1, -1, 1_420_070_400L);
            rb.commitIn(sw, Map.of(BIG, bigText(lines, 1, every)), 0, -1, 1_420_070_401L);
            tx.commit();
        }
        return rb.root;
    }

    /**
     * A merge-heavy history: from the trunk, branch off two side lines and merge them back, repeated {@code groups} times ({@code 1 + 3 * groups} revisions,
     * {@code groups} merges). Each revision edits one small file ({@code f0..f19}). Revision 0 creates all the files.
     */
    public static Path mergeHeavy(int groups) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        Map<String, Integer> version = new HashMap<>();
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            Map<String, byte[]> first = new HashMap<>();
            for (int f = 0; f < 20; f++) {
                first.put("f" + f, small("f" + f, 0));
                version.put("f" + f, 0);
            }
            rb.commitIn(sw, first, -1, -1, 1_420_070_400L);
            int trunk = 0;
            int next = 1;
            for (int g = 0; g < groups; g++) {
                int a = next++;
                rb.commitIn(sw, edit(version, g * 3), trunk, -1, 1_420_070_400L + a);
                int b = next++;
                rb.commitIn(sw, edit(version, g * 3 + 1), trunk, -1, 1_420_070_400L + b);
                int m = next++;
                rb.commitIn(sw, edit(version, g * 3 + 2), a, b, 1_420_070_400L + m);
                trunk = m;
            }
            tx.commit();
        }
        return rb.root;
    }

    private static Map<String, byte[]> edit(Map<String, Integer> version, int k) {
        String name = "f" + (k % 20);
        int v = version.merge(name, 1, Integer::sum);
        return Map.of(name, small(name, v));
    }

    private static byte[] small(String name, int v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            sb.append(name).append(" line ").append(i).append(i == v % 30 ? " v" + v : "").append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }
}
