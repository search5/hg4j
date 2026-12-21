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
package io.github.search5.hg4j.hooks;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.api.Hg;
import java.util.Map;

/**
 * Common part of the contexts that hooks receive. A context can be used only while the hook runs.
 *
 * <p>Frequently used values are also available through typed accessors of the sub-contexts.
 */
public interface HookContext {

    /**
     * Returns the hook point.
     *
     * @return the point, or {@code null} for another Mercurial hook name wired with {@code java:name}
     */
    @Nullable HookPoint point();

    /**
     * Returns a <b>read-only</b> {@code Hg} that sees the repository as it is while the hook runs. The
     * changesets just received are visible.
     *
     * @apiNote The view has the scope {@code INCLUDING_SECRET}; {@code includingSecretAndHidden()} on it gives a read-only sibling
     *     that ends with the hook, and what it reads must not be put into a response without a decision.
     *     Calling a write command throws {@link IllegalStateException}. The handle cannot be used after
     *     the hook ends, and only on the thread that called the hook.
     * @return the read-only handle
     */
    Hg repository();

    /**
     * Returns the hook variables, with the same names and text values as the {@code HG_*} environment
     * variables a shell hook receives.
     *
     * @apiNote The process environment is not mixed in. A variable without a value is the empty string.
     * @return an immutable map
     */
    Map<String, String> env();
}
