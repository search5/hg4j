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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.verify.VerifyProblem;
import java.util.List;

/**
 * Result of {@code VerifyCommand}.
 *
 * <p>Damage is reported in this value and is not an exception. Only a check that cannot be started raises one.
 *
 * @param ok no errors at all (true even with warnings; corresponds to exit status 0)
 * @param errorCount number of errors, exact even if {@code problems} was truncated
 * @param warningCount number of warnings, exact
 * @param changesets number of changesets counted
 * @param fileRevisions number of file revisions counted
 * @param files number of files counted
 * @param problems damaged items, up to the first {@code maxKeptProblems}
 * @param problemsTruncated whether the items were cut at that limit
 * @param firstDamagedRevision number of the first damaged changeset if it can be known, otherwise {@code null}
 * @param abandoned whether a remaining transaction or a half-rolled-back marker was found and recovery was
 *     advised
 * @param lockless whether, because of a stale lock, the check ran without the lock and only up to the changelog as
 *     it was at the start
 * @param largefiles counts of the largefiles check if it was chosen, otherwise {@code null}
 */
public record VerifyReport(boolean ok, long errorCount, long warningCount, long changesets, long fileRevisions,
                           long files, List<VerifyProblem> problems, boolean problemsTruncated,
                           @Nullable Long firstDamagedRevision, boolean abandoned, boolean lockless,
                           @Nullable LargefilesVerification largefiles) {}
