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

import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.BookmarkInfo;
import java.util.List;

/**
 * Lists bookmarks. Obtained with {@code hg.bookmarks()}; it takes no input.
 *
 * @apiNote Returns every bookmark whose target is in the visible range of the handle (reserved {@code yona/...} names included; one
 * pointing at a secret changeset appears only with a secret-including handle), sorted by name bytes. Names excluded from exchange
 * are listed locally. Lines naming an unknown node are skipped. Use {@link BookmarkCommand} to write.
 */
public interface BookmarkListCommand extends HgCommand<List<BookmarkInfo>> {

    @Override
    List<BookmarkInfo> call() throws HgRepositoryException;
}
