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
package io.github.search5.hg4j.internal.exchange.apply;

import io.github.search5.hg4j.internal.common.RepoPathRules;
import java.util.Arrays;

/**
 * Memory of paths that already passed {@link RepoPathRules#isValidPath}; only byte-for-byte equal paths skip the check.
 *
 * <p>Received manifests repeat nearly the same paths, so this reduces path validation to about one check per distinct path.
 *
 * @implNote Open-addressing hash table of byte arrays with at most 2^17 entries; beyond that nothing more is remembered and
 *     every unknown path is checked each time. Only valid paths are stored. Not thread safe.
 */
final class ValidPaths {
    private static final int MAX_ENTRIES = 1 << 17;

    private byte[][] table = new byte[256][];
    private int count;

    /** Returns whether {@code t[from, to)} is a valid repository path, using the memory when possible. */
    boolean isValid(byte[] t, int from, int to) {
        int mask = table.length - 1;
        int h = 1;
        for (int i = from; i < to; i++) {
            h = h * 31 + t[i];
        }
        int s = (h ^ h >>> 15) & mask;
        while (table[s] != null) {
            byte[] e = table[s];
            if (Arrays.equals(e, 0, e.length, t, from, to)) {
                return true;
            }
            s = (s + 1) & mask;
        }
        byte[] path = Arrays.copyOfRange(t, from, to);
        if (!RepoPathRules.isValidPath(path)) {
            return false;
        }
        if (count < MAX_ENTRIES) {
            if ((count + 1) * 2 > table.length) {
                grow();
                mask = table.length - 1;
                s = (h ^ h >>> 15) & mask;
                while (table[s] != null) {
                    s = (s + 1) & mask;
                }
            }
            table[s] = path;
            count++;
        }
        return true;
    }

    private void grow() {
        byte[][] old = table;
        table = new byte[old.length * 2][];
        int mask = table.length - 1;
        for (byte[] e : old) {
            if (e == null) {
                continue;
            }
            int h = 1;
            for (byte b : e) {
                h = h * 31 + b;
            }
            int s = (h ^ h >>> 15) & mask;
            while (table[s] != null) {
                s = (s + 1) & mask;
            }
            table[s] = e;
        }
    }
}
