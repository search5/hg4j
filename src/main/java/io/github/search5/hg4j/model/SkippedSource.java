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

import io.github.search5.hg4j.NodeId;

/**
 * One source that a graft skipped. The result carries the source node and the reason.
 *
 * @param source the source node
 * @param reason the reason
 */
public record SkippedSource(NodeId source, Reason reason) {

    /** Reason for skipping. Only applies when no base is given; only ancestors of the destination named in the request are examined. */
    public enum Reason {
        /** The source is a merge changeset. The application may use this to refuse a rebase. */
        MERGE,
        /** The source is an ancestor of the destination (or the destination itself). */
        ANCESTOR,
        /** An ancestor of the destination was already grafted from the source (the source's {@code source} is an ancestor, or an ancestor has the same {@code source}). */
        GRAFTED
    }
}
