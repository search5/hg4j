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
package io.github.search5.hg4j.server;

import io.github.search5.hg4j.NodeId;
import java.util.List;

/**
 * What a request that publishes changesets does to each branch. Immutable.
 *
 * <p>"Heads" here are the heads of the group without a topic: public changesets and drafts that carry no {@code topic} extra,
 * on one branch. Hidden and secret changesets do not count.
 *
 * @param branches one entry for each branch that has a changeset this request makes public, ordered by the smallest revision
 *     among its new heads, then by name; never empty
 * @param viaPhaseHeadsPart whether the request carried a {@code phase-heads} part that makes changesets public
 * @param viaPushkey whether the request carried a {@code pushkey} that makes a changeset public
 */
public record PublishSummary(List<BranchChange> branches, boolean viaPhaseHeadsPart, boolean viaPushkey) {

    /**
     * The effect on one branch.
     *
     * @param branch the branch name
     * @param moved the changesets of this branch that become public, oldest first (revisions that arrive in the same request
     *     included)
     * @param headsBefore the number of heads without a topic after the changegroups are applied and before the phases move
     * @param headsAfter the number of those heads once the changesets in {@code moved} are public
     * @param newHeads heads after the request that were not heads when the transaction began, oldest first (a head that arrives
     *     and is published in the same request is included)
     */
    public record BranchChange(String branch, List<NodeId> moved, int headsBefore, int headsAfter, List<NodeId> newHeads) {}
}
