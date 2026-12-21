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

import io.github.search5.hg4j.internal.common.TextDecoding;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Implementation of {@link RepoPath}: the bytes of a path inside the repository, plus an optional ISO-8859-1 alternative for string input. */
final class RepoPathImpl extends RepoPath implements io.github.search5.hg4j.internal.common.TextPath {
    private final byte[] bytes;
    private final byte @org.jspecify.annotations.Nullable [] latin1;

    RepoPathImpl(byte[] bytes) {
        this(bytes, null);
    }

    RepoPathImpl(byte[] bytes, byte @org.jspecify.annotations.Nullable [] latin1) {
        this.bytes = bytes;
        this.latin1 = latin1;
    }

    @Override
    public byte @org.jspecify.annotations.Nullable [] latin1Alternative() {
        return latin1 == null ? null : latin1.clone();
    }

    @Override
    public String text() {
        return TextDecoding.decode(bytes, StandardCharsets.ISO_8859_1);
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RepoPathImpl p && Arrays.equals(bytes, p.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return text();
    }
}
