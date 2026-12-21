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

import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.ConfigureResult;
import io.github.search5.hg4j.repo.ServerFeatures;

/**
 * Writes settings to {@code .hg/hgrc} atomically. Obtained with {@code hg.configure()}.
 *
 * <p>Typed server feature options ({@link ServerFeatures}), arbitrary keys and removals are written in one call. Applications
 * may still write the file themselves.
 *
 * @apiNote Atomic: other readers see either the old or the new content, never a half-written file; existing lines and comments
 * are preserved (only lines of changed keys are rewritten); on failure the old file stays. Writing an identical value is not a
 * change (absent from {@link ConfigureResult#changedKeys()}); if nothing changes the file is not rewritten.
 * @apiNote Entries of {@code ServerFeatures} that are {@code null} are not written; a non-null value sets that one key. Trust
 * rules of the repository and the environment's {@code configOverride} precedence are reader-side rules; this command only
 * writes the file.
 * @apiNote Keys that are read-ignored ({@code ui.ssh}, {@code clone-bundles.upload-command}, {@code delete-command},
 * {@code [encode]}, {@code [decode]}, {@code [merge-tools]}, {@code [pager]}, {@code ui.merge}, {@code ui.editor},
 * {@code ui.pager}, {@code ui.formatted}) cannot be set: {@code setValue} fails with {@code HgRejectedException(USAGE)}, as do a key
 * that could start another line or section (line breaks, NUL, brackets, {@code =}, {@code :}) and a value with a line break or
 * NUL. Values are not otherwise checked by {@code setValue}; the typed {@link ServerFeatures} options cannot name a wrong value.
 * @apiNote The repository format ({@code requires}) cannot be changed by this command. It does not take the write lock (it edits
 * a settings file, not repository data), so two callers that edit the same file at the same time can lose a change; serialize
 * edits in the application. The new content is written to a temporary file and renamed into place. Cancellation and deadlines are not accepted (short operation).
 * @apiNote Errors: {@code HgRepositoryException(CONFIG | IO)}, {@code HgRejectedException(USAGE)}.
 */
public interface ConfigureCommand extends HgCommand<ConfigureResult> {

    /**
     * Sets one key ({@code section.name = value}).
     *
     * @param section section name
     * @param name key name
     * @param value value; a multi-line value is rejected
     * @return this command
     */
    ConfigureCommand setValue(String section, String name, String value);

    /**
     * Removes one key; an absent key is ignored.
     *
     * @param section section name
     * @param name key name
     * @return this command
     */
    ConfigureCommand unsetValue(String section, String name);

    /**
     * Writes a bundle of server feature options.
     *
     * @param features options; when called several times, a later value for a key replaces an earlier one, and keys set only
     *        by an earlier call stay
     * @return this command
     */
    ConfigureCommand setServerFeatures(ServerFeatures features);

    @Override
    ConfigureResult call() throws HgRepositoryException, HgRejectedException;
}
