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

import java.util.Arrays;
import java.util.HexFormat;

/** Implementation of {@link NodeId}: an immutable 20-byte value. */
final class NodeIdImpl extends NodeId {
    static final NodeIdImpl ZERO = new NodeIdImpl(new byte[20]);

    private final byte[] bytes;

    private NodeIdImpl(byte[] bytes) {
        this.bytes = bytes;
    }

    static NodeIdImpl of(byte[] twenty) {
        if (twenty == null || twenty.length != 20) {
            throw new IllegalArgumentException("a node is 20 bytes");
        }
        return new NodeIdImpl(twenty.clone());
    }

    static NodeIdImpl ofHex(String hex) {
        if (hex == null || hex.length() != 40) {
            throw new IllegalArgumentException("a node is 40 hex digits");
        }
        try {
            return new NodeIdImpl(HexFormat.of().parseHex(hex));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("a node is 40 hex digits", e);
        }
    }

    @Override
    public String toHex() {
        return HexFormat.of().formatHex(bytes);
    }

    @Override
    public String toShortHex(int length) {
        if (length < 0 || length > 40) {
            throw new IllegalArgumentException("length must be 0..40");
        }
        return toHex().substring(0, length);
    }

    @Override
    public byte[] toBytes() {
        return bytes.clone();
    }

    @Override
    public boolean isZero() {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int compareTo(NodeId other) {
        return Arrays.compareUnsigned(bytes, ((NodeIdImpl) other).bytes);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof NodeIdImpl n && Arrays.equals(bytes, n.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return toHex();
    }
}
