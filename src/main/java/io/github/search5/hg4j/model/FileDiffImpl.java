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
package io.github.search5.hg4j.model;

import io.github.search5.hg4j.query.DiffBody;
import io.github.search5.hg4j.query.DiffStatus;
import java.io.IOException;
import java.io.OutputStream;
import org.jspecify.annotations.Nullable;

/**
 * Implementation of {@link FileDiff}, for library internal use. It holds the structure of the entry together with
 * the text Mercurial would produce.
 */
public final class FileDiffImpl extends FileDiff {
    private final String path;
    private final @Nullable String oldPath;
    private final DiffStatus status;
    private final @Nullable FileKind oldKind;
    private final @Nullable FileKind newKind;
    private final DiffBody body;
    private final byte[] text;

    /**
     * Creates the entry. Intended for use by the library.
     *
     * @param path new path
     * @param oldPath old path, or {@code null}
     * @param status status
     * @param oldKind A-side kind, or {@code null}
     * @param newKind B-side kind, or {@code null}
     * @param body content
     * @param text the Mercurial text; not copied
     */
    public FileDiffImpl(String path, @Nullable String oldPath, DiffStatus status, @Nullable FileKind oldKind,
            @Nullable FileKind newKind, DiffBody body, byte[] text) {
        this.path = path;
        this.oldPath = oldPath;
        this.status = status;
        this.oldKind = oldKind;
        this.newKind = newKind;
        this.body = body;
        this.text = text;
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public @Nullable String oldPath() {
        return oldPath;
    }

    @Override
    public DiffStatus status() {
        return status;
    }

    @Override
    public @Nullable FileKind oldKind() {
        return oldKind;
    }

    @Override
    public @Nullable FileKind newKind() {
        return newKind;
    }

    @Override
    public DiffBody body() {
        return body;
    }

    @Override
    public void writeText(OutputStream out) throws IOException {
        out.write(text);
    }
}
