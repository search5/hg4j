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

/**
 * Result of {@code PhaseCommand}.
 *
 * @apiNote Targets that could not be moved are not an exception.
 * @param changed number of changesets whose phase changed (ancestors or descendants of the targets count too)
 * @param notMoved number of targets not changed because they could not be raised without force
 */
public record PhaseResult(int changed, int notMoved) {}
