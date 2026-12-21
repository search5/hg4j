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

import io.github.search5.hg4j.hooks.HgHooks;
import org.jspecify.annotations.Nullable;
import java.nio.file.Path;
import java.util.Map;

/**
 * Environment in which hooks run.
 *
 * @param repoRoot repository root, the working directory of shell hooks (resolved to its real path)
 * @param baseEnv environment of the server process; {@code HG_*} variables are added to it
 * @param hgExecutable path given to the {@code HG} variable; if {@code null}, the {@code hg} on {@code PATH}, and if there is none, no variable
 * @param environmentHooks Java hooks that belong to the environment
 */
public record HookRuntime(Path repoRoot, Map<String, String> baseEnv, @Nullable Path hgExecutable, HgHooks environmentHooks) {}
