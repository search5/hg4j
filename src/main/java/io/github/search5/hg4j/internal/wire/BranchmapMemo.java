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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers the {@code branchmap} and {@code heads} responses inside the process, together with a repository key.
 *
 * <p>On a miss it reads the on-disk cache ({@link BranchCache}) that write commands maintain, and when that is missing or does
 * not match it computes the answer. A read request never writes anything to disk. The in-memory memo is kept next to the disk
 * cache with the same key: while a server runs for a long time it avoids re-reading and parsing the files on every request, and
 * repeated requests are fast even for a repository whose writer could not create a cache, such as a read-only one.
 *
 * <p>The key is {@link BranchCache#key}: the size and last entry of the changelog index, phaseroots, bookmarks, requires,
 * localtags, the working-copy parents, and the length and last 4 KiB of the obsstore. Since the key is read before the answer,
 * a repository change in between gives the next request a different key and so a recomputation. The memo is not used (the answer is computed
 * without any cache) when the repository is pending, or when {@link BranchCache#key} returns {@code null}: a {@code journal},
 * {@code 00changelog.i.a}, {@code phaseroots.pending} or {@code bookmarks.pending} exists, the changelog index is not a version 1
 * non-inline index (so a small inline repository is excluded) or is empty, or the working-directory parents cannot be read.
 *
 * @apiNote Thread safe. At most 1024 repositories are remembered; the least recently used one is dropped first.
 * @implNote Memos are keyed by the absolute normalized {@code .hg} path and store clones of the response bytes, both when
 *     stored and when returned, so callers cannot alter them. Locks are held only around map access, never while computing.
 */
final class BranchmapMemo {
    private static final int MAX_REPOS = 1024;

    private record Memo(byte[] key, Map<String, byte[]> out) {}

    private static final Map<Path, Memo> MEMOS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, Memo> eldest) {
            return size() > MAX_REPOS;
        }
    };

    /** Computes the branch data without any cache. */
    interface Compute {
        BranchCache.Data run() throws IOException;
    }

    private static final java.util.concurrent.atomic.AtomicInteger HITS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger DISK_HITS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger COMPUTES = new java.util.concurrent.atomic.AtomicInteger();

    private BranchmapMemo() {}

    /** For tests: the number of answers served from memory. */
    static int hits() {
        return HITS.get();
    }

    /** For tests: the number of answers served from the disk cache. */
    static int diskHits() {
        return DISK_HITS.get();
    }

    /** For tests: the number of answers computed without a cache. */
    static int computes() {
        return COMPUTES.get();
    }

    /**
     * Returns the response text for {@code branchmap} or {@code heads}, from memory, from the disk cache, or by computing.
     *
     * @param repo the open repository
     * @param cmd {@code branchmap} or {@code heads} ({@code lheads} gives the same text as {@code heads})
     * @param compute called only when neither memory nor disk has the data
     * @return a copy of the response bytes
     * @throws IOException if the key, the cache or the computation cannot be read
     */
    static byte[] get(OpenRepo repo, String cmd, Compute compute) throws IOException {
        BranchCache.Key k = repo.pending() ? null : BranchCache.key(repo.layout());
        if (k == null) {
            COMPUTES.incrementAndGet();
            return format(cmd, compute.run());
        }
        byte[] key = k.joined();
        Path id = repo.layout().hgDir().toAbsolutePath().normalize();
        synchronized (MEMOS) {
            Memo m = MEMOS.get(id);
            if (m != null && Arrays.equals(m.key, key)) {
                byte[] out = m.out.get(cmd);
                if (out != null) {
                    HITS.incrementAndGet();
                    return out.clone();
                }
            }
        }
        BranchCache.Data d = BranchCache.read(repo.layout(), k);
        if (d != null) {
            DISK_HITS.incrementAndGet();
        } else {
            COMPUTES.incrementAndGet();
            d = compute.run();
        }
        byte[] out = format(cmd, d);
        synchronized (MEMOS) {
            Memo m = MEMOS.get(id);
            if (m == null || !Arrays.equals(m.key, key)) {
                m = new Memo(key, new HashMap<>());
                MEMOS.put(id, m);
            }
            m.out.put(cmd, out.clone());
        }
        return out;
    }

    /** Formats the branch data as the response for {@code cmd}. */
    private static byte[] format(String cmd, BranchCache.Data d) {
        return cmd.equals("branchmap") ? SearchCommands.formatBranchmap(d) : SearchCommands.formatHeads(d);
    }

    /** For tests: forgets everything remembered. */
    static void clear() {
        synchronized (MEMOS) {
            MEMOS.clear();
        }
    }
}
