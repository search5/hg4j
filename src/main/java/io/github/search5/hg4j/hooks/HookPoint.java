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
 * Points at which a Java hook receives a typed context.
 *
 * <p>Other Mercurial hook names ({@code precommit}, {@code pretxnclose}, {@code preoutgoing} and so on) can
 * only be wired with the configuration {@code java:name}; they receive the base {@link HookContext} and read
 * values through {@code env()}.
 */
public enum HookPoint {
    /** Gate before every write; an optional extension called only if the application registered one. Context: {@link TransactionContext}. */
    PRE_TRANSACTION,
    /** Once, before applying, for every unbundle request that changes the repository. Context: {@link ChangegroupContext} (without nodes). */
    PRE_CHANGEGROUP,
    /** For every bookmark or phase update. Context: {@link PushkeyContext}. */
    PRE_PUSHKEY,
    /** Only for a pushkey that was applied. Context: {@link PushkeyContext}. A post hook ({@link HgPostHook}, no return value); an exception does not undo the change and is reported as a {@code WARNING} event. */
    POST_PUSHKEY,
    /**
     * Once for each changegroup that brought at least one new changeset. A Java hook is also called when there
     * are no new changesets but the request released changesets from secret
     * ({@link ChangegroupContext#revealedNodes()}). Context: {@link ChangegroupContext}. A post hook
     * ({@link HgPostHook}, no return value); an exception does not undo the change and is reported as a
     * {@code WARNING} event.
     */
    POST_CHANGEGROUP,
    /** For each new changeset of a write without a working copy (commit, tag, sign, merge, squash, graft). Context: {@link CommitContext}. */
    PRE_COMMIT_CHANGESET
}
