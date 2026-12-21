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

/**
 * Context of {@link HookPoint#PRE_PUSHKEY} and {@link HookPoint#POST_PUSHKEY}.
 *
 * @apiNote The hooks run both for bookmark parts inside bundle2 and for the {@code pushkey} command,
 *     including when it is inside a {@code batch}.
 */
public interface PushkeyContext extends HookContext {

    /**
     * Returns the pushkey namespace.
     *
     * @return {@code bookmarks} or {@code phases}
     */
    String namespace();

    /**
     * Returns the key.
     *
     * @return the bookmark name, or the node for a phase
     */
    String key();

    /**
     * Returns the old value.
     *
     * @return for a bookmark the 40-digit node, or the empty string when it is created; for a phase a number
     *     such as {@code "1"} or {@code "0"}
     */
    String oldValue();

    /**
     * Returns the new value.
     *
     * @return for a bookmark the 40-digit node, or the empty string when it is deleted
     */
    String newValue();
}
