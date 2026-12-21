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
package io.github.search5.hg4j.internal.http;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Compares a request path with the repository address to decide what the request addresses.
 *
 * @apiNote A malformed percent encoding in a path is reported as {@link BadPercentException}; the HTTP layer answers it with 400.
 */
public final class RepoAddress {
    private static final List<String> LFS_BATCH = List.of(".git", "info", "lfs", "objects", "batch");

    private RepoAddress() {}

    /** Where a path lies relative to the repository address. */
    public enum Kind {
        /** The repository address itself: wire protocol requests. */
        WIRE,
        /** The LFS batch endpoint, {@code .git/info/lfs/objects/batch} below the address. */
        LFS_BATCH,
        /** An LFS object, {@code .hg/lfs/objects/<oid>} below the address. */
        LFS_OBJECT,
        /** Outside the repository address, or below it but not a known path. */
        OUTSIDE }

    /**
     * The comparison result.
     *
     * @param kind the position of the path
     * @param oid the object id; present only for {@link Kind#LFS_OBJECT}
     */
    public record Match(Kind kind, @Nullable String oid) {
        static final Match WIRE = new Match(Kind.WIRE, null);
        static final Match OUTSIDE = new Match(Kind.OUTSIDE, null);
    }

    /**
     * Compares the request path with the repository address.
     *
     * @param requestPath the request path, still percent-encoded
     * @param base the repository address, still percent-encoded
     * @return the position of the path relative to {@code base}
     * @throws BadPercentException on a malformed percent encoding
     * @implNote Both are split at {@code /} and every piece is percent-decoded (UTF-8) before comparison. Leading repeated slashes
     *     and trailing slashes are ignored; an empty piece in the middle makes a different path. The LFS batch path tolerates
     *     empty pieces, the object path does not.
     */
    public static Match match(String requestPath, String base) throws BadPercentException {
        List<String> uri = pieces(requestPath);
        List<String> prefix = pieces(base);
        if (uri.size() < prefix.size() || !uri.subList(0, prefix.size()).equals(prefix)) {
            return Match.OUTSIDE;
        }
        List<String> rest = uri.subList(prefix.size(), uri.size());
        if (rest.isEmpty()) {
            return Match.WIRE;
        }
        List<String> compact = new ArrayList<>();
        for (String p : rest) {
            if (!p.isEmpty()) {
                compact.add(p);
            }
        }
        if (compact.equals(LFS_BATCH)) {
            return new Match(Kind.LFS_BATCH, null);
        }
        if (rest.size() == 4 && rest.get(0).equals(".hg") && rest.get(1).equals("lfs") && rest.get(2).equals("objects")
                && !rest.get(3).isEmpty()) {
            return new Match(Kind.LFS_OBJECT, rest.get(3));
        }
        return Match.OUTSIDE;
    }

    /** Splits a path into percent-decoded pieces. Empty pieces at the start and the end are dropped; those in the middle stay. */
    static List<String> pieces(String path) throws BadPercentException {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                out.add(decode(path.substring(start, i)));
                start = i + 1;
            }
        }
        while (!out.isEmpty() && out.get(0).isEmpty()) {
            out.remove(0);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    private static String decode(String piece) throws BadPercentException {
        if (piece.indexOf('%') < 0) {
            return piece;
        }
        byte[] raw = piece.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '%') {
                boolean room = i + 2 < raw.length;
                int h = room ? FormArgs.hex(raw[i + 1]) : -1;
                int l = room ? FormArgs.hex(raw[i + 2]) : -1;
                if (h < 0 || l < 0) {
                    throw new BadPercentException("bad percent encoding");
                }
                out.write(h << 4 | l);
                i += 2;
            } else {
                out.write(raw[i]);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
