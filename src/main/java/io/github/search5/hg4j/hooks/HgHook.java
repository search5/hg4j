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
 * Java hook that runs before a change is applied and may reject it. It is a functional interface, so from
 * Kotlin it can be written as {@code HgHook { ctx -> true }}.
 *
 * <p>Hooks that run after the change is applied use {@link HgPostHook}, which has no return value.
 *
 * @apiNote Return {@code true} to allow and {@code false} to reject; the client then sees
 *     {@code <hook name> hook failed}. Throwing {@link HgHookAbortException} rejects and passes its reason to
 *     the client as it is. Any other exception also cancels, but the message carries no internal
 *     information.
 * @apiNote Called on the thread that handles the request. At the same hook point, shell hooks run first and
 *     must all succeed before a Java hook is called. (This holds for the hook types that can reject; a pre hook
 *     only exists for those.)
 * @param <C> the context type
 */
@FunctionalInterface
public interface HgHook<C extends HookContext> {

    /**
     * Runs the hook.
     *
     * @param context the context; valid only during the call
     * @return {@code true} to allow, {@code false} to reject
     * @throws Exception to reject; see the class description for how the exception is reported
     */
    boolean run(C context) throws Exception;
}
