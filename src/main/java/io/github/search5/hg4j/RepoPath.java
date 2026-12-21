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
package io.github.search5.hg4j;

/**
 * Immutable repository path held as its <b>original bytes</b>.
 *
 * <p>Use it only when a file whose byte sequence maps to the same string as another, or a path that is not
 * UTF-8, must be addressed exactly by bytes. Inputs that take a string find the bytes by the rule below
 * (UTF-8 if it matches, else ISO-8859-1), so a string is normally enough. The {@code rawPath()} accessors on
 * results share the same bytes and use no extra memory.
 *
 * @apiNote The text form ({@link #text()}) is the path decoded as UTF-8; if the bytes are not valid UTF-8,
 *     the whole path is read as ISO-8859-1.
 */
public abstract class RepoPath {

    /** Restricts subclassing to this library. */
    RepoPath() {}

    /**
     * Creates a path from text, finding its bytes by the UTF-8 rule, with an ISO-8859-1 alternative when the
     * text is also representable that way.
     *
     * @param text the path text
     * @return the path
     * @throws IllegalArgumentException if the text has an unpaired surrogate
     */
    public static RepoPath of(String text) {
        try {
            java.nio.ByteBuffer b = java.nio.charset.StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text));
            byte[] out = new byte[b.remaining()];
            b.get(out);
            byte[] alt = null;
            if (text.chars().allMatch(c -> c <= 0xff)) {
                byte[] latin = text.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
                alt = java.util.Arrays.equals(latin, out) ? null : latin;
            }
            return new RepoPathImpl(out, alt);
        } catch (java.nio.charset.CharacterCodingException e) {
            // Replacing an unpaired surrogate with ? would address a different path.
            throw new IllegalArgumentException("the path text has an unpaired surrogate", e);
        }
    }

    /**
     * Creates a path from raw bytes.
     *
     * @param bytes the path bytes; copied
     * @return the path
     */
    public static RepoPath ofBytes(byte[] bytes) {
        return new RepoPathImpl(bytes.clone());
    }

    /**
     * Returns the text form.
     *
     * @return the path decoded as UTF-8, or as ISO-8859-1 if the bytes are not valid UTF-8
     */
    public abstract String text();

    /**
     * Returns the original bytes.
     *
     * @return a copy of the bytes
     */
    public abstract byte[] bytes();
}
