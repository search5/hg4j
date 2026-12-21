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
package io.github.search5.hg4j.internal.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Locations of revlog files inside the store: filelog index and data names, LFS objects, and the list of all filelogs.
 *
 * <p>Names are returned as store-relative byte arrays because encoded store names are not necessarily valid text.
 * None of the lookups requires the file to exist unless stated.
 */
public final class StoreFiles {
    private StoreFiles() {}

    /**
     * Resolves a store-relative name to a file path.
     *
     * @param layout the repository layout
     * @param storeRelative the store-relative name; interpreted as UTF-8
     * @return the path under the store directory
     */
    public static Path resolve(RepoLayout layout, byte[] storeRelative) {
        return layout.storeDir().resolve(new String(storeRelative, StandardCharsets.UTF_8));
    }

    /**
     * Returns the store-relative name of a file's filelog index ({@code .i}); the file need not exist.
     *
     * @param layout the repository layout
     * @param repoPath the repository path of the tracked file
     * @return the encoded store-relative index name
     */
    public static byte[] filelogIndex(RepoLayout layout, byte[] repoPath) {
        return StorePathEncoder.encode(repoPath, ".i", layout.storeLayout());
    }

    /**
     * Returns the store-relative name of a file's filelog data file ({@code .d}); the file need not exist.
     *
     * @param layout the repository layout
     * @param repoPath the repository path of the tracked file
     * @return the encoded store-relative data name
     * @implNote The name is computed directly from the path, so a hashed name is derived independently of the
     *     {@code .i} name. {@link #dataName} starts from an index name only and scans the whole {@code fncache} for a
     *     hashed name, so callers that handle many files should use this method.
     */
    public static byte[] filelogData(RepoLayout layout, byte[] repoPath) {
        return StorePathEncoder.encode(repoPath, ".d", layout.storeLayout());
    }

    /**
     * Derives the data file name from an index file name.
     *
     * @param layout the repository layout
     * @param indexRelative the store-relative name of an index file, ending in {@code .i}
     * @return the store-relative data name
     * @throws IOException on I/O failure while reading {@code fncache}
     * @throws IllegalArgumentException when the name does not end in {@code .i}
     * @implNote A plain name only changes its extension. A hashed name ({@code dh/} prefix) cannot be inverted, so
     *     the {@code fncache} is scanned for the {@code .i} line whose encoding equals {@code indexRelative}, and the
     *     {@code .d} name is encoded from that line. If no line matches, or the layout has no {@code fncache}, the
     *     plain extension swap is returned. The scan is linear in the size of {@code fncache}.
     */
    public static byte[] dataName(RepoLayout layout, byte[] indexRelative) throws IOException {
        int n = indexRelative.length;
        if (n < 2 || indexRelative[n - 2] != '.' || indexRelative[n - 1] != 'i') {
            throw new IllegalArgumentException("index file name does not end with .i");
        }
        byte[] plain = indexRelative.clone();
        plain[n - 1] = 'd';
        boolean hashed = n >= 3 && indexRelative[0] == 'd' && indexRelative[1] == 'h' && indexRelative[2] == '/';
        if (!hashed || !layout.storeLayout().hasFncache()) {
            return plain;
        }
        StoreLayout sl = layout.storeLayout();
        byte[][] found = new byte[1][];
        Fncache.forEachLine(layout, line -> {
            int m = line.length;
            if (m < 2 || line[m - 2] != '.' || line[m - 1] != 'i') {
                return true;
            }
            if (Arrays.equals(StorePathEncoder.encodeSuffixName(line, sl), indexRelative)) {
                byte[] d = line.clone();
                d[m - 1] = 'd';
                found[0] = StorePathEncoder.encodeSuffixName(d, sl);
                return false;
            }
            return true;
        });
        return found[0] != null ? found[0] : plain;
    }

    /**
     * Returns the location of an LFS object: {@code lfs/objects/<first 2 characters>/<remaining 62 characters>} under the
     * store directory. The file need not exist.
     *
     * @param layout the repository layout
     * @param sha256Hex the object id, 64 lowercase hexadecimal characters
     * @return the object file path
     * @throws IllegalArgumentException when the id is not 64 lowercase hexadecimal characters
     */
    public static Path lfsObject(RepoLayout layout, String sha256Hex) {
        if (sha256Hex.length() != 64) {
            throw new IllegalArgumentException("LFS oid must be 64 hex digits");
        }
        for (int i = 0; i < 64; i++) {
            char c = sha256Hex.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                throw new IllegalArgumentException("LFS oid must be lowercase hex");
            }
        }
        return layout.storeDir().resolve("lfs").resolve("objects").resolve(sha256Hex.substring(0, 2))
                .resolve(sha256Hex.substring(2));
    }

    /**
     * Lists all filelog index files of the repository.
     *
     * @param layout the repository layout
     * @return store-relative index names as bytes, in {@code fncache} order or in order of first appearance in the changelog
     * @throws IOException on I/O failure while reading {@code fncache} or the changelog
     * @implNote With an {@code fncache} layout the {@code data/...i} lines are encoded and returned without checking the
     *     disk. Without one, the file names of every changelog entry are collected, deduplicated, encoded, and only
     *     those whose index file exists on disk are returned; this reads the whole changelog.
     */
    public static List<byte[]> filelogIndexFiles(RepoLayout layout) throws IOException {
        StoreLayout sl = layout.storeLayout();
        List<byte[]> out = new ArrayList<>();
        if (sl.hasFncache()) {
            Fncache.forEachLine(layout, line -> {
                int n = line.length;
                if (n > 7 && line[n - 2] == '.' && line[n - 1] == 'i' && line[0] == 'd' && line[1] == 'a' && line[2] == 't'
                        && line[3] == 'a' && line[4] == '/') {
                    out.add(StorePathEncoder.encodeSuffixName(line, sl));
                }
                return true;
            });
            return out;
        }
        Revlog cl = Revlog.open(layout.storeDir().resolve("00changelog.i"), layout.storeDir().resolve("00changelog.d"));
        Set<String> seen = new HashSet<>();
        for (int r = 0; r < cl.count(); r++) {
            for (byte[] f : ChangesetCodec.parse(cl.rawText(r)).files()) {
                if (seen.add(new String(f, StandardCharsets.ISO_8859_1))) {
                    byte[] idx = filelogIndex(layout, f);
                    if (Files.isRegularFile(resolve(layout, idx))) {
                        out.add(idx);
                    }
                }
            }
        }
        return out;
    }
}
