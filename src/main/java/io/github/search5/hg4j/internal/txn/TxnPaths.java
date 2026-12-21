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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.WindowsNames;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.StorePathEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Maps the (location, logical path) pairs of a transaction file list to real files of this repository.
 *
 * <p>Location {@code ""} is the {@code store} directory, in which the logical path is encoded with the store path encoding;
 * location {@code plain} is the {@code .hg} directory of the repository being written, used as is.
 *
 * @implNote Every logical path is checked first so that a damaged or hostile journal cannot point outside the repository.
 */
final class TxnPaths {
    /** Location of the store directory (empty text) and of the plain {@code .hg} directory. */
    static final String STORE = "";
    static final String PLAIN = "plain";

    private final RepoLayout layout;

    TxnPaths(RepoLayout layout) {
        this.layout = layout;
    }

    /** Returns the repository layout. */
    RepoLayout layout() {
        return layout;
    }

    /** Returns the store directory. */
    Path storeDir() {
        return layout.storeDir();
    }

    /** Returns the {@code .hg} directory of the repository being written. */
    Path plainDir() {
        return layout.hgDir();
    }

    /**
     * Checks the shape of a logical path: an empty path, an absolute path, an empty, {@code .} or {@code ..} component, and a
     * NUL byte are rejected.
     *
     * @throws TxnException of kind {@code CORRUPT} when the path is malformed
     */
    static void checkLogical(byte[] path) throws TxnException {
        if (path.length == 0 || path[0] == '/') {
            throw bad();
        }
        int start = 0;
        for (int i = 0; i <= path.length; i++) {
            if (i < path.length && path[i] == 0) {
                throw bad();
            }
            if (i == path.length || path[i] == '/') {
                int n = i - start;
                if (n == 0 || n == 1 && path[start] == '.' || n == 2 && path[start] == '.' && path[start + 1] == '.') {
                    throw bad();
                }
                start = i + 1;
            }
        }
    }

    private static TxnException bad() {
        return new TxnException(HgErrorKind.CORRUPT, "transaction file list names a path outside the repository");
    }

    /**
     * Turns an encoded store name into a file name.
     *
     * @implNote Layouts that escape bytes (fncache, encode) produce ASCII only. The old plain layout uses the raw bytes as the
     *     name, so bytes that are not valid UTF-8 are rejected with {@code UNSUPPORTED_OPTION}; otherwise they would silently
     *     become a different file.
     */
    private static String fileName(byte[] enc) throws TxnException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(enc)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new TxnException(HgErrorKind.UNSUPPORTED_OPTION, "store layout cannot name a file with bytes that are not UTF-8");
        }
    }

    /**
     * Resolves a journal entry to a file.
     *
     * @param location {@link #STORE} or {@link #PLAIN}
     * @param logical the logical path bytes
     * @return the file; it may not exist
     * @throws TxnException of kind {@code CORRUPT} for a malformed path or an unknown location, {@code UNSUPPORTED_OPTION}
     *     when the layout cannot name the file on this file system
     */
    Path resolve(String location, byte[] logical) throws TxnException {
        checkLogical(logical);
        if (PLAIN.equals(location)) {
            return plainDir().resolve(new String(logical, StandardCharsets.UTF_8));
        }
        if (!STORE.equals(location)) {
            throw new TxnException(HgErrorKind.CORRUPT, "transaction file list has an unknown location");
        }
        byte[] enc = StorePathEncoder.encodeLogical(logical, layout.storeLayout());
        String name = fileName(enc);
        // layouts without fncache do not encode names that Windows reads differently (backslash, device names, ...)
        if (!layout.storeLayout().hasFncache() && WindowsNames.appliesTo(storeDir())
                && !java.util.Arrays.stream(name.split("/")).allMatch(WindowsNames::safe)) {
            throw new TxnException(HgErrorKind.UNSUPPORTED_OPTION, "store layout cannot name this file on this file system");
        }
        return storeDir().resolve(name);
    }
}
