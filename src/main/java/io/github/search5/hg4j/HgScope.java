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
package io.github.search5.hg4j;

/**
 * Read scope attached to a handle ({@code Hg}): a closed value that decides whether secret changesets and hidden
 * (obsolete, archived or internal) changesets are visible.
 *
 * <p>There are exactly three values: {@link #VISIBLE} (the default), {@link #INCLUDING_SECRET} (like a plain
 * {@code hg} command) and {@link #INCLUDING_SECRET_AND_HIDDEN} (like {@code hg --hidden}). As in Mercurial, turning
 * hidden on also shows secret changesets; there is no scope that shows hidden changesets but not secret ones.
 *
 * @apiNote Immutable and thread safe. Several scopes may be open on the same repository at once without
 *     affecting each other.
 * @apiNote {@link #VISIBLE} is the default. Secret and hidden changesets are then treated as absent for tip,
 *     branches, heads, tags, bookmarks, name resolution, cat, manifest, trees, history, status and archive. Naming
 *     a node or revision number directly is not an explicit request to include them. Hex prefix and 40-character
 *     node resolution do not count secret changesets at all.
 * @apiNote {@link #INCLUDING_SECRET} and {@link #INCLUDING_SECRET_AND_HIDDEN} are obtained by application code only,
 *     through {@code hg.includingSecret()} and {@code hg.includingSecretAndHidden()} (or {@code OpenOptions.scope}).
 *     The library never derives a scope from user input such as a revision string, the shape of a name, or the
 *     {@code (use --hidden to access hidden revisions)} hint in an error message.
 * @apiNote <strong>Hidden scope warning.</strong> A hidden changeset can be a draft its author deliberately threw
 *     away (for example a commit that contained a password and was amended), and
 *     {@link #INCLUDING_SECRET_AND_HIDDEN} also shows every secret changeset. Handing this scope, or anything read
 *     through it, to other users is the application's responsibility.
 * @apiNote Compatibility: the interface is sealed, so a Java pattern {@code switch} or a Kotlin {@code when}
 *     used as an expression that lists only {@link Visible} and {@link IncludingSecret} without a
 *     {@code default}/{@code else} branch no longer compiles. Code that used {@code includesSecret()} to mean "not
 *     the default scope" should compare with {@link #VISIBLE} or call {@link #includesHidden()} explicitly: a
 *     handle whose {@code includesSecret()} is true may now also show hidden changesets.
 */
public sealed interface HgScope permits HgScope.Visible, HgScope.IncludingSecret, HgScope.IncludingSecretAndHidden {

    /** Default scope; secret and hidden changesets are excluded. */
    HgScope VISIBLE = new Visible();

    /** Scope that includes secret changesets; use only when application code asks for it explicitly. */
    HgScope INCLUDING_SECRET = new IncludingSecret();

    /**
     * Scope that includes secret and hidden changesets (every changeset), like {@code hg --hidden}; use only when
     * application code asks for it explicitly.
     */
    HgScope INCLUDING_SECRET_AND_HIDDEN = new IncludingSecretAndHidden();

    /**
     * Tells whether this scope includes secret changesets.
     *
     * @return {@code true} for {@link #INCLUDING_SECRET} and {@link #INCLUDING_SECRET_AND_HIDDEN}
     */
    boolean includesSecret();

    /**
     * Tells whether this scope includes hidden changesets.
     *
     * @return {@code true} only for {@link #INCLUDING_SECRET_AND_HIDDEN}; when it is {@code true},
     *     {@link #includesSecret()} is {@code true} too
     */
    boolean includesHidden();

    /** The default scope; see {@link HgScope#VISIBLE}. */
    record Visible() implements HgScope {
        @Override public boolean includesSecret() { return false; }
        @Override public boolean includesHidden() { return false; }
    }

    /** The scope that includes secrets; see {@link HgScope#INCLUDING_SECRET}. */
    record IncludingSecret() implements HgScope {
        @Override public boolean includesSecret() { return true; }
        @Override public boolean includesHidden() { return false; }
    }

    /** The scope that includes secret and hidden changesets; see {@link HgScope#INCLUDING_SECRET_AND_HIDDEN}. */
    record IncludingSecretAndHidden() implements HgScope {
        @Override public boolean includesSecret() { return true; }
        @Override public boolean includesHidden() { return true; }
    }
}
