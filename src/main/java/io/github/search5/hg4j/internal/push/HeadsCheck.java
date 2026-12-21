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
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * Checks the {@code heads} argument of an {@code unbundle} request against the repository.
 *
 * @apiNote The check is made once, against the state visible when reception of the request starts. It protects a push from
 *     racing with another one; the check is not repeated under the lock.
 */
public final class HeadsCheck {
    private static final HexFormat HEX = HexFormat.of();

    private HeadsCheck() {}

    /**
     * Tells whether the client's view of the heads matches the repository.
     *
     * @param repo the open repository
     * @param arg the decoded {@code heads} argument: {@code 666f726365} ({@code force} in hex) always matches;
     *     {@code 686173686564 <hex>} ({@code hashed}) is compared with the SHA-1 of the sorted served heads; any other
     *     text is a space-separated list of hex nodes that must equal the served heads exactly
     * @return true when the arguments match
     * @throws IOException if reading the repository fails
     * @throws IllegalArgumentException if the argument contains invalid hex
     * @implNote The heads are the topological heads of the served (visible) part, highest revision first; an empty repository has
     *     the single head of the null revision. The explicit list is compared in that order, the hashed form over the heads
     *     sorted bytewise; these two orders are what the push protocol defines.
     */
    public static boolean matches(OpenRepo repo, String arg) throws IOException {
        if (arg.equals("666f726365")) {
            return true;
        }
        RepoState st = RepoState.of(repo);
        List<byte[]> heads = servedHeads(st);
        if (heads.isEmpty()) {
            heads = List.of(new byte[20]); // an empty repository has one head: the null node
        }
        if (arg.startsWith("686173686564 ")) {
            String hex = arg.substring("686173686564 ".length()).strip();
            byte[] want = HEX.parseHex(hex);
            List<byte[]> sorted = new ArrayList<>(heads);
            sorted.sort(Arrays::compareUnsigned);
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                for (byte[] h : sorted) {
                    md.update(h);
                }
                return Arrays.equals(md.digest(), want);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
        String t = arg.strip();
        List<byte[]> given = new ArrayList<>();
        if (!t.isEmpty()) {
            for (String w : t.split(" ")) {
                given.add(HEX.parseHex(w));
            }
        }
        if (given.size() != heads.size()) {
            return false;
        }
        for (int i = 0; i < given.size(); i++) {
            if (!Arrays.equals(given.get(i), heads.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Topological heads of the served (visible) revisions, highest revision number first. */
    static List<byte[]> servedHeads(RepoState st) {
        int n = st.count();
        java.util.BitSet hasChild = new java.util.BitSet(n);
        for (int r = 0; r < n; r++) {
            if (st.isServed(r)) {
                int p1 = st.revlog().p1(r);
                int p2 = st.revlog().p2(r);
                if (p1 >= 0) {
                    hasChild.set(p1);
                }
                if (p2 >= 0) {
                    hasChild.set(p2);
                }
            }
        }
        List<byte[]> out = new ArrayList<>();
        for (int r = n - 1; r >= 0; r--) {
            if (st.isServed(r) && !hasChild.get(r)) {
                out.add(st.revlog().node(r));
            }
        }
        return out;
    }

}
