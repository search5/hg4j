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
package io.github.search5.hg4j.errors;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.model.LfsObjectRef;
import java.util.List;

/**
 * Thrown when a name, node, path or object cannot be found.
 *
 * <p>Typical kinds: {@code UNKNOWN}, {@code HIDDEN}, {@code AMBIGUOUS}, {@code NOT_A_FILE},
 * {@code NOT_A_FOLDER}, {@code LFS_MISSING}, {@code CENSORED}, {@code TAGMISSING}.
 *
 * @apiNote The general contract of {@link HgException} applies: the message has no server path and the
 *     repository is left unchanged.
 * @apiNote In the default read scope, secret and hidden changesets are reported with this class, and the
 *     message never contains the node, description or paths of a secret changeset.
 * @apiNote A path given to a read command that cannot open a filelog (a {@code ..} component, an absolute path, NUL; {@code .} components and repeated or
 *     trailing {@code /} are removed first) is reported as {@code UNKNOWN}, the same as a missing path, and the
 *     message does not reveal the path structure. Write commands report such a path as
 *     {@code HgRejectedException} with kind {@code PATH}.
 * @apiNote For {@code LFS_MISSING}, {@link #missingObjects()} lists the missing objects (one for cat, possibly
 *     several for archive and merge); for other kinds it is empty.
 */
public final class HgLookupException extends HgException {

    private static final long serialVersionUID = 1L;

    private final transient List<LfsObjectRef> missingObjects;
    private final transient @Nullable NodeId blockedSource;
    private final transient List<NodeId> unprocessedSources;

    /**
     * Creates the exception. Intended for use by the library.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     */
    public HgLookupException(String message, HgErrorKind kind) {
        super(message, kind, null);
        this.missingObjects = List.of();
        this.blockedSource = null;
        this.unprocessedSources = List.of();
    }

    /**
     * Creates the exception with a cause. Intended for use by the library.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    public HgLookupException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(message, kind, cause);
        this.missingObjects = List.of();
        this.blockedSource = null;
        this.unprocessedSources = List.of();
    }

    /**
     * Creates an {@code LFS_MISSING} exception. Intended for use by the library.
     *
     * @param message message safe to show to users
     * @param missingObjects the missing LFS objects; copied
     */
    public HgLookupException(String message, List<LfsObjectRef> missingObjects) {
        super(message, HgErrorKind.LFS_MISSING, null);
        this.missingObjects = List.copyOf(missingObjects);
        this.blockedSource = null;
        this.unprocessedSources = List.of();
    }

    /**
     * Creates an {@code LFS_MISSING} exception for a graft that was blocked. Intended for use by the library.
     *
     * @param message message safe to show to users
     * @param missingObjects the missing LFS objects; copied
     * @param blockedSource the graft source that was blocked, or {@code null}
     * @param unprocessedSources the graft sources not processed, in the order given
     */
    public HgLookupException(String message, List<LfsObjectRef> missingObjects, @Nullable NodeId blockedSource,
            List<NodeId> unprocessedSources) {
        super(message, HgErrorKind.LFS_MISSING, null);
        this.missingObjects = List.copyOf(missingObjects);
        this.blockedSource = blockedSource;
        this.unprocessedSources = List.copyOf(unprocessedSources);
    }

    /**
     * Returns the LFS objects missing from the repository (path, oid and size).
     *
     * <p>An application can use the list to choose the objects to pass to
     * {@code hg.fetchObjects().setObjects(...)}.
     *
     * @return an immutable list; non-empty only when {@link #kind()} is {@code LFS_MISSING}
     */
    public List<LfsObjectRef> missingObjects() {
        return missingObjects;
    }

    /**
     * Returns the graft source that was blocked by a missing LFS object.
     *
     * @return the node, or {@code null} if the failure is not a graft or does not apply
     */
    public @Nullable NodeId blockedSource() {
        return blockedSource;
    }

    /**
     * Returns the graft sources that were not processed.
     *
     * @apiNote The repository is unchanged: everything was rolled back.
     * @return the sources in the order given; empty if the failure is not a graft
     */
    public List<NodeId> unprocessedSources() {
        return unprocessedSources;
    }
}
