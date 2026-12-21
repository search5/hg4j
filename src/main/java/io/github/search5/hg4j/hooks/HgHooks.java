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
import java.util.List;

/**
 * Immutable collection of hook registrations. It is given to the environment
 * ({@code HgEnvironment.Builder.hooks}) and to a request (a server object, or the {@code setHooks} of a write
 * command).
 *
 * <p>Registration styles:
 * <ul>
 *   <li>Named hooks: {@link Builder#named(String, HgHook)} for pre hooks and
 *       {@link Builder#namedPost(String, HgPostHook)} for post hooks. A configuration entry such as
 *       {@code [hooks] prepushkey.guard = java:ref-guard} runs the hook of that name at that place. A name
 *       matches {@code [A-Za-z0-9_.-]+}, is case sensitive, and surrounding whitespace is trimmed.</li>
 *   <li>Unnamed hooks: one registration method per hook point ({@link HgHook} for pre, {@link HgPostHook} for
 *       post); they are called in registration order.</li>
 * </ul>
 *
 * @apiNote Immutable. Named lookup: the request's names first, then the environment's; on the same name the
 *     request wins.
 * @apiNote A name that is not registered, or is malformed, is checked when the hook runs. For a hook that can
 *     reject, the action is cancelled with {@code HgRejectedException} of kind {@code HOOK} and the message
 *     {@code <hook name> hook is invalid: no such java hook}. For a post hook only a warning event
 *     ({@code HgEvent.Kind.WARNING}) is recorded.
 * @apiNote Order: shell hooks run first. For a hook type that can reject, all of them must succeed and the first failure
 *     stops the point. For a post type (which cannot reject), every shell hook runs even if one fails; a failure
 *     is recorded only as a warning and the Java hooks still follow. Java hooks then run (1) the {@code java:}
 *     entries of the configuration, in configuration file order, (2) the environment's unnamed hooks,
 *     (3) the request's unnamed hooks. If one rejects, the later ones do not run.
 * @apiNote Shell hooks: a {@code python:} value is never run (a rejectable type is cancelled, a post type only warns).
 *     A hook defined only in an untrusted configuration file is not run either (cancelled for a rejectable type,
 *     warning for a post type). The command runs through {@code /bin/sh -c} ({@code cmd.exe} on Windows) in the
 *     repository root with the process environment plus {@code HG_*} variables; {@code <name>:run-with-plain}
 *     sets {@code HGPLAIN} for the command: {@code true} (the default) sets {@code 1}; {@code false} always sets an empty value, even if the server process inherited one; {@code auto} sets {@code 1} when the server process has {@code HGPLAIN} or {@code HGPLAINEXCEPT} in its environment (even empty), otherwise an empty value.
 *     {@code HG_PENDING} is passed to the hooks that run before a transaction closes ({@code pretxnchangegroup},
 *     {@code pretxncommit}, and for {@code pretxnclose}, {@code pretxnclose-bookmark}, {@code pretxnclose-phase} only
 *     if pending data was written). With {@code push.pushvars.server=true}, pushvars of a push reach shell hooks as
 *     {@code HG_USERVAR_<KEY>}; a key that is not letters, digits and underscores is left out, and only that one.
 *     If the receiver of the output has a size limit and it was exceeded, a hook point that can reject is
 *     rejected with {@code <type> hook output exceeds the limit}.
 * @apiNote Cancellation of a shell hook: a hook that can reject ends, with its child processes, as soon as the request
 *     is cancelled or its deadline passes (the call fails with kind {@code CANCELLED}). A hook that cannot reject is
 *     given 5 seconds after the cancellation was seen, and at least 1 second of its own run, and then ends with a warning.
 */
public abstract class HgHooks {

    HgHooks() {}

    /**
     * Returns a builder with no hooks.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new HgHooksImpl.BuilderImpl();
    }

    /**
     * Finds a named pre hook.
     *
     * @param name the hook name
     * @return the hook, or {@code null} if none is registered
     */
    public abstract @Nullable HgHook<? super HookContext> findNamed(String name);

    /**
     * Finds a named post hook.
     *
     * @param name the hook name
     * @return the hook, or {@code null} if none is registered
     */
    public abstract @Nullable HgPostHook<? super HookContext> findNamedPost(String name);

    /**
     * Returns the unnamed pre hooks of a hook point.
     *
     * @apiNote Type safety is guaranteed by the registration methods.
     * @param point the hook point
     * @return the hooks in registration order; empty if {@code point} is a post point
     */
    public abstract List<HgHook<? extends HookContext>> unnamedFor(HookPoint point);

    /**
     * Returns the unnamed post hooks of a hook point.
     *
     * @param point the hook point
     * @return the hooks in registration order; empty if {@code point} is a pre point
     */
    public abstract List<HgPostHook<? extends HookContext>> unnamedPostFor(HookPoint point);

    /**
     * Builder for {@link HgHooks}.
     */
    public interface Builder {
        /**
         * Registers a pre hook that {@code java:name} in the configuration refers to. It receives the base
         * context so that it can serve any hook point; cast to get the typed context.
         *
         * @param name the hook name
         * @param hook the hook
         * @return this builder
         */
        Builder named(String name, HgHook<? super HookContext> hook);

        /**
         * Registers a post hook that {@code java:name} in the configuration refers to for a post hook point.
         *
         * @apiNote Referring to a name registered with {@link #named} from a post point is treated like an
         *     unknown name and produces a warning.
         * @param name the hook name
         * @param hook the hook
         * @return this builder
         */
        Builder namedPost(String name, HgPostHook<? super HookContext> hook);

        /**
         * Registers an unnamed hook for {@link HookPoint#PRE_TRANSACTION}.
         *
         * @param hook the hook
         * @return this builder
         */
        Builder onPreTransaction(HgHook<TransactionContext> hook);

        /**
         * Registers an unnamed hook for {@link HookPoint#PRE_CHANGEGROUP}.
         *
         * @param hook the hook
         * @return this builder
         */
        Builder onPreChangegroup(HgHook<ChangegroupContext> hook);

        /**
         * Registers an unnamed hook for {@link HookPoint#PRE_PUSHKEY}.
         *
         * @param hook the hook
         * @return this builder
         */
        Builder onPrePushkey(HgHook<PushkeyContext> hook);

        /**
         * Registers an unnamed hook for {@link HookPoint#POST_PUSHKEY}.
         *
         * @param hook the hook
         * @return this builder
         */
        Builder onPostPushkey(HgPostHook<PushkeyContext> hook);

        /**
         * Registers an unnamed hook for {@link HookPoint#POST_CHANGEGROUP}.
         *
         * @param hook the hook
         * @return this builder
         */
        Builder onPostChangegroup(HgPostHook<ChangegroupContext> hook);

        /**
         * Registers an unnamed hook for {@link HookPoint#PRE_COMMIT_CHANGESET}.
         *
         * @param hook the hook
         * @return this builder
         */
        Builder onPreCommitChangeset(HgHook<CommitContext> hook);

        /**
         * Creates the hooks.
         *
         * @return an immutable {@link HgHooks}
         */
        HgHooks build();
    }
}
