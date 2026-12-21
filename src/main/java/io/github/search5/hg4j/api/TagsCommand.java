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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.TagInfo;
import java.util.List;

/**
 * Lists tags, or returns the value of one tag name. Obtained with {@code hg.tags()}.
 *
 * <p>The {@code .hgtags} files of all topological heads the handle's scope shows are merged and overridden by {@code .hg/localtags}. There is no
 * input that chooses how to read: tags are always read from the heads. The list contains the virtual tag {@code tip}, ordered by
 * (revision number of the target, name) in descending order. Each {@code .hgtags} revision is read once. With {@link #setName}
 * only one name is resolved and the result is a list of that single entry (node, local flag, visibility).
 *
 * @apiNote Private tags: the list of a default handle has no private tags, and {@link TagInfo#visibility()} is {@code null}. The
 * entries of {@code hg.includingSecret().tags()} and {@code hg.includingSecretAndHidden().tags()} carry a public or private
 * mark. If the same name exists both publicly and privately, there is one entry with the merged value of that scope, marked
 * {@code PRIVATE}. {@code PRIVATE} covers both a tag that depends on a secret changeset and a tag that is visible only because
 * hidden changesets are included; a caller that must tell them apart reads the phase of the target with {@code changesets()}.
 * A tag whose target is hidden is left out unless the scope includes hidden changesets. The application decides who may use a
 * handle that includes secret or hidden changesets.
 * @apiNote Errors: in list mode {@code HgRepositoryException(CORRUPT | IO)} and, with a deadline or interrupt, {@code TIMEOUT} or {@code CANCELLED}; with {@link #setName}, an unknown name gives
 * {@code HgLookupException(UNKNOWN)}.
 */
public interface TagsCommand extends HgCommand<List<TagInfo>> {

    /**
     * Restricts the result to one tag name.
     *
     * @param name tag name; names are equal only if their bytes are equal; the default is the full list
     * @return this command
     */
    TagsCommand setName(String name);

    /**
     * Returns the tags.
     *
     * @return the tag list, or a list of one entry when a name was set
     * @throws HgLookupException if the name set with {@link #setName} does not exist, or on timeout or cancellation
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    List<TagInfo> call() throws HgLookupException, HgRepositoryException;

    /**
     * Sets the deadline of one call.
     *
     * @apiNote The deadline is counted from the start of {@code call()}; when it passes, the call fails with
     * {@code HgLookupException(TIMEOUT)} and there is no partial result. An interrupted thread gives {@code CANCELLED}. The
     * default is no deadline (only interruption is observed). Inside long loops the check runs about every 1024 steps. Same
     * contract as {@link StatusCommand#setTimeout}.
     *
     * @param timeout positive duration
     * @return this command
     */
    TagsCommand setTimeout(java.time.Duration timeout);
}
