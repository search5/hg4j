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

import io.github.search5.hg4j.spi.PublishedBundle;
import java.util.List;

/**
 * Result of {@code CloneBundlesCommand}. Immutable.
 *
 * @param created bundles this check created and added to the list (on the callback path, only those whose
 *     publish callback succeeded)
 * @param removed bundles removed from the list and whose files were deleted (an earlier one of the same format,
 *     or a format removed from the configuration); includes bundles that left the list only because the delete
 *     callback failed
 * @param skipped formats that were not created, with the reason
 */
public record CloneBundleRefreshResult(List<PublishedBundle> created, List<PublishedBundle> removed,
                                       List<CloneBundleSkip> skipped) {}
