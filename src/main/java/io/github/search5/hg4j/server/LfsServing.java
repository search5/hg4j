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

/**
 * Whether the HTTP server serves LFS.
 *
 * @apiNote The advertisement ({@code lfs}, {@code lfs-serve}, {@code streamreqs}) does not change with this
 *     value.
 */
public enum LfsServing {
    /** Follow the repository configuration (the default): serve if the {@code lfs} extension or requirement exists and {@code experimental.lfs.serve} is not false. */
    FOLLOW_CONFIG,
    /** Turn it on even if the configuration says false. For the check of pushed LFS objects it only ignores {@code experimental.lfs.serve}; a repository with neither the extension nor the requirement is not checked. */
    ENABLED,
    /** Turn it off, for example from a site setting of the application. The two LFS paths then answer 404, and the check of pushed LFS objects is skipped. */
    DISABLED
}
