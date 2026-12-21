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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;

/**
 * "Not found" family of query errors (name, node, path, object), carrying an {@link HgErrorKind}.
 *
 * @implNote Messages must not contain server paths or secret content.
 */
public final class QueryException extends IOException implements io.github.search5.hg4j.internal.common.StopPoint.Signal {
    private static final long serialVersionUID = 1L;
    private final HgErrorKind kind;
    private final transient java.util.List<MissingObject> missing;

    /**
     * One missing LFS object or large file, so the application can tell which file is affected.
     *
     * @param path repository path of the file
     * @param oid object id (LFS oid or largefile hash)
     * @param size expected size in bytes
     * @param largefile {@code true} for a largefile, {@code false} for an LFS object
     */
    public record MissingObject(String path, String oid, long size, boolean largefile) {}

    /**
     * Creates an error without a cause.
     *
     * @param kind error kind
     * @param message message without server paths or secret content
     */
    public QueryException(HgErrorKind kind, String message) {
        super(message);
        this.kind = kind;
        this.missing = java.util.List.of();
    }

    /**
     * Creates an {@link HgErrorKind#LFS_MISSING} error.
     *
     * @param message message
     * @param missing the missing objects; copied
     */
    public QueryException(String message, java.util.List<MissingObject> missing) {
        super(message);
        this.kind = HgErrorKind.LFS_MISSING;
        this.missing = java.util.List.copyOf(missing);
    }

    /**
     * Returns the missing objects.
     *
     * @return immutable list; empty unless the kind is {@link HgErrorKind#LFS_MISSING}
     */
    public java.util.List<MissingObject> missing() {
        return missing;
    }

    /**
     * Creates an error with a cause.
     *
     * @param kind error kind
     * @param message message without server paths or secret content
     * @param cause underlying cause
     */
    public QueryException(HgErrorKind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.missing = java.util.List.of();
    }

    /**
     * Returns the error kind.
     *
     * @return kind
     */
    public HgErrorKind kind() {
        return kind;
    }
}
