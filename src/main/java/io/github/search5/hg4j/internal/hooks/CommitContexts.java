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
package io.github.search5.hg4j.internal.hooks;

import io.github.search5.hg4j.BookmarkMove;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.CommitContext;
import io.github.search5.hg4j.hooks.HookPoint;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Builds the {@link CommitContext} for writes that have no working copy (commit, tag, sign, merge, squash, graft).
 *
 * @implNote The context always reports {@link HookPoint#PRE_COMMIT_CHANGESET}. Its environment is the given one plus
 *     {@code HG_HOOKTYPE=pretxncommit}, as an immutable copy. The repository is obtained lazily from the supplier on each call.
 */
public final class CommitContexts {
    private CommitContexts() {}

    /**
     * Creates the context.
     *
     * @param repository read-only view of the repository as it is before the transaction closes (the new changeset is visible)
     * @param env {@code HG_*} environment of the same hook
     * @param node the new changeset, as 40 hex digits
     * @param parent1 first parent, 40 hex digits (all zeros if there is none)
     * @param parent2 second parent; if it is {@code null}, empty, or all zeros, the changeset has one parent
     * @param branch branch name of the new changeset
     * @param user committer
     * @param kind operation that creates the changeset
     * @param moves bookmark moves made by the operation
     * @param tagNames tags created by the operation
     * @param tagTarget target of the created tags, or {@code null} if the operation creates none
     * @return the context
     */
    public static CommitContext of(Supplier<Hg> repository, Map<String, String> env, String node, String parent1, @Nullable String parent2,
            String branch, String user, OperationKind kind, List<BookmarkMove> moves, List<String> tagNames, @Nullable String tagTarget) {
        Map<String, String> copy = HookKinds.contextEnv(env, "pretxncommit");
        NodeId id = NodeId.fromHex(node);
        List<NodeId> parents = parent2 == null || parent2.isEmpty() || parent2.matches("0+")
                ? List.of(NodeId.fromHex(parent1))
                : List.of(NodeId.fromHex(parent1), NodeId.fromHex(parent2));
        List<BookmarkMove> bm = List.copyOf(moves);
        List<String> names = List.copyOf(tagNames);
        NodeId target = tagTarget == null ? null : NodeId.fromHex(tagTarget);
        return new CommitContext() {
            @Override
            public HookPoint point() {
                return HookPoint.PRE_COMMIT_CHANGESET;
            }

            @Override
            public Hg repository() {
                return repository.get();
            }

            @Override
            public Map<String, String> env() {
                return copy;
            }

            @Override
            public NodeId node() {
                return id;
            }

            @Override
            public List<NodeId> parents() {
                return parents;
            }

            @Override
            public String branch() {
                return branch;
            }

            @Override
            public String user() {
                return user;
            }

            @Override
            public OperationKind operation() {
                return kind;
            }

            @Override
            public List<BookmarkMove> bookmarkMoves() {
                return bm;
            }

            @Override
            public List<String> tagNames() {
                return names;
            }

            @Override
            public @Nullable NodeId tagTarget() {
                return target;
            }
        };
    }
}
