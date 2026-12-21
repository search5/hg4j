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
import java.util.List;

/**
 * Operational state of a repository, produced read-only by {@code HealthCommand}: it does not break a stale
 * lock and does not write a marker. It lets an operator see leftover locks and transactions, for example after a
 * container restart, without knowing the paths.
 *
 * @param locks locks that exist now; empty if none
 * @param interrupted whether a remaining transaction ({@code journal}) exists; if so writes are refused and
 *     {@code recover} rolls it back
 * @param interruptedName name of the remaining transaction; {@code null} if {@code interrupted} but the name
 *     file ({@code journal.desc}) is missing or unreadable, and always {@code null} if {@code interrupted} is
 *     {@code false}
 * @param rollbackMarker the half-rolled-back marker if there is one, otherwise {@code null}
 */
public record RepositoryHealth(List<LockState> locks, boolean interrupted, @Nullable String interruptedName,
                               @Nullable RollbackMarker rollbackMarker) {}
