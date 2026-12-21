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
package io.github.search5.hg4j.model;

/**
 * Counts from the largefiles check of verify (Mercurial prints
 * {@code searching N changesets for largefiles} and {@code verified existence|contents of N revisions of M largefiles}).
 *
 * @param changesetsSearched number of changesets examined: the total if all revisions were examined, otherwise 1
 *     (also 1 when the working copy has no parent)
 * @param revisions number of large file revisions checked (a missing or damaged object is counted too)
 * @param largefiles number of large file names in those revisions
 * @param allRevisions whether all revisions were examined ({@code --lfa})
 * @param contentsChecked whether the SHA-1 of the object content was also checked ({@code --lfc}); if false
 *     only existence was checked
 */
public record LargefilesVerification(long changesetsSearched, long revisions, long largefiles, boolean allRevisions,
                                     boolean contentsChecked) {}
