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
package io.github.search5.hg4j.api;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.hooks.HgHooks;

/**
 * Per-request hook input for write commands, for hooks that depend on the request's circumstances (for example the current user
 * session).
 *
 * @apiNote Application-wide hooks belong to the environment; on equal names the request's hook wins. At one hook point of a type that can reject, all
 * shell hooks must succeed before Java hooks are called; for a post type a failing shell hook only leaves a warning and the Java
 * hooks still run. A dry run calls no hooks.
 *
 * @param <C> the concrete command type
 */
public interface HookedCommand<C extends HookedCommand<C>> {

    /**
     * Sets the hooks for this request.
     *
     * @param hooks hooks, or {@code null} for none
     * @return this command
     */
    C setHooks(@Nullable HgHooks hooks);
}
