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
package io.github.search5.hg4j.internal.sig;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** Builds the text handed to an external signer: the node as 40 lower-case hex digits plus a newline, 41 bytes. */
public final class OpenPgpSigner {
    private OpenPgpSigner() {}

    /**
     * Returns the text to sign for a changeset.
     *
     * @param node 20-byte changeset node
     * @return 41 ASCII bytes: lower-case hex node and {@code \n}
     */
    public static byte[] signingText(byte[] node) {
        return (HexFormat.of().formatHex(node) + "\n").getBytes(StandardCharsets.US_ASCII);
    }
}
