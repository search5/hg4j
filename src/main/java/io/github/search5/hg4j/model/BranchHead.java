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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.query.BranchState;

/**
 * One entry of a branch list, or one head of a branch.
 *
 * @param branch the branch name
 * @param node for a branch list the tip of the branch, for a head list the head
 * @param state for a branch list open, inactive or closed; for a head list {@code OPEN} or {@code CLOSED} (a
 *     head with the extra {@code close})
 */
public record BranchHead(BranchName branch, NodeId node, BranchState state) {}
