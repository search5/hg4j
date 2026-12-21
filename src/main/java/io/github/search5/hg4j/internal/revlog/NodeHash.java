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
package io.github.search5.hg4j.internal.revlog;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Computes revlog node ids: SHA-1 over the two parent nodes (smaller first) followed by the text.
 *
 * <p>Stateless utility; all methods are thread safe.
 */
public final class NodeHash {
    private NodeHash() {}

    /**
     * Starts a node digest with both parents already fed in.
     *
     * @param p1 first parent node, 20 bytes (all zero for no parent)
     * @param p2 second parent node, 20 bytes (all zero for no parent)
     * @return a SHA-1 state; feed the text into it and call {@code digest()} to obtain the node
     * @throws IllegalStateException if SHA-1 is not available
     * @implNote The parents are fed in unsigned byte order, the smaller one first, whatever their position.
     */
    public static MessageDigest start(byte[] p1, byte[] p2) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            if (Arrays.compareUnsigned(p1, p2) <= 0) {
                md.update(p1);
                md.update(p2);
            } else {
                md.update(p2);
                md.update(p1);
            }
            return md;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Computes the node of a text.
     *
     * @param p1 first parent node, 20 bytes (all zero for no parent)
     * @param p2 second parent node, 20 bytes (all zero for no parent)
     * @param text the full text
     * @return the 20-byte SHA-1 of the smaller parent, the larger parent and the text
     */
    public static byte[] of(byte[] p1, byte[] p2, byte[] text) {
        MessageDigest md = start(p1, p2);
        md.update(text);
        return md.digest();
    }
}
