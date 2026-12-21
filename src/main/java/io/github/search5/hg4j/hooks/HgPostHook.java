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
 * Java hook that runs after a change has been applied. It cannot reject and has no return value. It is a
 * functional interface: {@code ctx -> log(ctx)} in Java, {@code HgPostHook { ctx -> log(ctx) }} in Kotlin.
 *
 * <p>Hooks that run before the change and may reject it use {@link HgHook}.
 *
 * @apiNote Called only for changes that were applied, never for a cancelled request.
 * @apiNote An exception does not undo the applied change and does not stop server processing or the reply. It
 *     is reported as an {@code HgEvent.Kind.WARNING} event (or to {@code System.Logger} when there is no
 *     listener) and is not sent to the client.
 * @apiNote If one post hook fails, the remaining post hooks are still called. They are all called even if the
 *     client disconnected, as long as the change was applied.
 * @apiNote Called on the thread that handles the request, after the shell hooks.
 * @param <C> the context type
 */
@FunctionalInterface
public interface HgPostHook<C extends HookContext> {

    /**
     * Runs the hook.
     *
     * @param context the context; valid only during the call
     * @throws Exception on failure; see the class description for how it is reported
     */
    void run(C context) throws Exception;
}
