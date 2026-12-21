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
import java.util.List;
import io.github.search5.hg4j.NodeId;

/**
 * Thrown when a limit is exceeded. Limits are set by {@code HgLimits} and by per-command setters.
 *
 * <p>Typical kinds: {@code TOO_LARGE}, {@code TOO_BIG}, {@code RESOURCE}, {@code LIMIT_EXCEEDED}
 * ({@code BUSY} is accepted by the mapping but no code raises it today).
 *
 * @apiNote The general contract of {@link HgException} applies: the message has no server path and the
 *     repository is left unchanged.
 * @apiNote A graft stopped by a {@code RESOURCE} limit also reports {@link #blockedSource()} and
 *     {@link #unprocessedSources()}.
 */
public final class HgLimitException extends HgException {

    private static final long serialVersionUID = 1L;

    private final transient @Nullable NodeId blockedSource;
    private final transient List<NodeId> unprocessedSources;

    /**
     * Creates the exception.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     */
    public HgLimitException(String message, HgErrorKind kind) {
        super(message, kind, null);
        this.blockedSource = null;
        this.unprocessedSources = List.of();
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param cause the underlying failure, or {@code null}
     */
    public HgLimitException(String message, HgErrorKind kind, @Nullable Throwable cause) {
        super(message, kind, cause);
        this.blockedSource = null;
        this.unprocessedSources = List.of();
    }

    /**
     * Creates the exception for a graft stopped by a {@code RESOURCE} limit. Intended for use by the library.
     *
     * @param message message safe to show to users
     * @param kind the error kind
     * @param blockedSource the source changeset that hit the limit
     * @param unprocessedSources the sources not processed, in the order given
     */
    public HgLimitException(String message, HgErrorKind kind, @Nullable NodeId blockedSource, List<NodeId> unprocessedSources) {
        super(message, kind, null);
        this.blockedSource = blockedSource;
        this.unprocessedSources = List.copyOf(unprocessedSources);
    }

    /**
     * Returns the graft source that was blocked by the {@code RESOURCE} limit.
     *
     * @return the node, or {@code null} if the failure is not a graft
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
