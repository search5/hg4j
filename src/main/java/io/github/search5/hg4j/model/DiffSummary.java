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

import java.util.List;

/**
 * Completion result of a diff, available after the stream was read to the end.
 *
 * @param files number of entries produced
 * @param added total number of added lines (text entries only)
 * @param removed total number of removed lines
 * @param tooLarge number of "too large" entries
 * @param skipped number of "skipped" entries
 * @param truncated whether the output was cut at the limit on the number of files; the number of later files is
 *     then unknown
 * @param missingObjects LFS files that could not be compared because the object is missing (path, oid, size), so
 *     that an application using only text can tell
 */
public record DiffSummary(int files, long added, long removed, int tooLarge, int skipped, boolean truncated,
                          List<LfsObjectRef> missingObjects) {}
