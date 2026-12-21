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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.NodeId;

/**
 * One large file object that is pointed to but not in the repository. Immutable.
 *
 * <p>Results of pull, unbundle, fork and fetchObjects carry a list of these. The failure of one object does not
 * cancel the operation but is put in this list. No substitute content (an empty file, pointer text) is put in place
 * of an object.
 *
 * @param kind kind of object
 * @param id oid (LFS) or hash (largefile); {@code null} when there is no object name, as for a malformed standin
 *     skipped by fork or pull
 * @param size size in bytes; -1 if unknown (a largefile's size is unknown)
 * @param path path of the file that points to the object, inside the repository (not a server file path)
 * @param changeset one changeset that points to the object, or {@code null} if unknown
 * @param reason why it could not be fetched
 */
public record UnfetchedObject(ObjectKind kind, @Nullable String id, long size, String path, @Nullable NodeId changeset,
                              Reason reason) {

    /** Reason an object could not be fetched. */
    public enum Reason {
        /** This operation has no source to fetch objects from (unbundle). The application moves them or fetches them again. */
        NO_SOURCE,
        /** The batch request failed (HTTP error, response format). */
        REQUEST_FAILED,
        /** Authentication failed. */
        AUTH,
        /** The object has its own {@code error}, or there is no download action. */
        NOT_AVAILABLE,
        /** The connection dropped during transfer. */
        DISCONNECTED,
        /** The length or hash does not match; what was received is not kept in the repository. */
        MISMATCH,
        /** The address policy rejected the address. */
        ADDRESS_REJECTED,
        /** There is no LFS address (SSH, or an unknown scheme). */
        NO_URL,
        /** The source repository does not have the object (a local source, or fork). */
        MISSING_AT_SOURCE
    }
}
