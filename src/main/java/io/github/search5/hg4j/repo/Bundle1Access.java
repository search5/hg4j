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
package io.github.search5.hg4j.repo;

import org.jspecify.annotations.Nullable;

/**
 * Permission for old clients (bundle1 exchange): {@code server.bundle1}, {@code .push} and {@code .pull}.
 *
 * @apiNote A {@code null} component means "not set": Mercurial's default is true, and push and pull follow
 *     {@code enabled}. The advertised capabilities do not change. The same shape is used for the generaldelta
 *     variant {@code bundle1gd*}, held by {@code ServerFeatures.bundle1GeneralDelta()}.
 * @param enabled allow everything ({@code server.bundle1})
 * @param push allow push ({@code .push})
 * @param pull allow pull ({@code .pull})
 */
public record Bundle1Access(@Nullable Boolean enabled, @Nullable Boolean push, @Nullable Boolean pull) {}
