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
 * Immutable value type for the 20-byte node that identifies a changeset.
 *
 * <p>Public APIs do not take a 40-digit hex string directly. A user-entered name is taken as a
 * {@code String} and resolved by a resolving command using the {@link RevisionSelector} rules; the result of
 * that resolution is this type. The zero node (20 zero bytes) means "none": the tip of an empty repository,
 * or no parent.
 *
 * @apiNote Immutable and thread safe. Equality and hash code depend on the 20 bytes. Ordering is by
 *     unsigned byte order and has nothing to do with revision numbers.
 */
public abstract class NodeId implements Comparable<NodeId> {

    /** Restricts subclassing to this library. */
    NodeId() {}

    /**
     * Creates a node from its 20 raw bytes.
     *
     * @param twentyBytes exactly 20 bytes; copied
     * @return the node
     * @throws IllegalArgumentException if the array is not 20 bytes long
     */
    public static NodeId fromBytes(byte[] twentyBytes) {
        return NodeIdImpl.of(twentyBytes);
    }

    /**
     * Parses 40 hex digits.
     *
     * @param fortyHex 40 hex digits, upper or lower case
     * @return the node
     * @throws IllegalArgumentException if the length is not 40 or a character is not a hex digit
     */
    public static NodeId fromHex(String fortyHex) {
        return NodeIdImpl.ofHex(fortyHex);
    }

    /**
     * Returns the zero node.
     *
     * @return the node of 20 zero bytes
     */
    public static NodeId zero() {
        return NodeIdImpl.ZERO;
    }

    /**
     * Returns the full hex form.
     *
     * @return 40 lower-case hex digits
     */
    public abstract String toHex();

    /**
     * Returns the leading part of the hex form, for short display.
     *
     * @apiNote Not for security decisions or identification; a short prefix is not unique.
     * @param length number of characters, 0 to 40
     * @return the first {@code length} lower-case hex digits
     * @throws IllegalArgumentException if {@code length} is outside 0..40
     */
    public abstract String toShortHex(int length);

    /**
     * Returns the raw bytes.
     *
     * @return a new 20-byte array
     */
    public abstract byte[] toBytes();

    /**
     * Tells whether this is the zero node.
     *
     * @return {@code true} if all 20 bytes are zero
     */
    public abstract boolean isZero();
}
