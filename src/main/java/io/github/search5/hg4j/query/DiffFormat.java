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
package io.github.search5.hg4j.query;

/**
 * Text output format of a diff.
 */
public enum DiffFormat {
    /** Only the unified diff of {@code hg diff}. */
    UNIFIED,
    /**
     * The {@code hg export} format: a header ({@code # HG changeset patch}, user, date, branch, node, parents),
     * the description, an empty line, then the diff body.
     *
     * @apiNote Usable only when one changeset was chosen ({@code setChangeset}). The header appears only in
     *     the text written by {@code DiffCommand.copyTo}, not in the entries of a {@code DiffStream}.
     */
    EXPORT,
    /**
     * The text of {@code hg diff --stat}: one line per file with a name column, the number of changed lines and
     * a {@code +}/{@code -} bar, then a final line {@code N files changed, X insertions(+), Y deletions(-)}
     * (width 80; the name column width is measured in characters).
     *
     * @apiNote Only {@code copyTo} writes this text; the entry stream ({@code call()}) behaves like
     *     {@link #UNIFIED}. A rename is shown as {@code source => new path}, a copy shows only the new path, and
     *     a binary file shows {@code Bin}.
     */
    STAT
}
