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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.repo.ServerFeatures;
import java.nio.file.Path;

/**
 * Creates an empty repository. Obtained with {@code Hg.init()}. The result is a newly opened {@link Hg} that the caller closes.
 *
 * <p>Inputs: required {@link #setDirectory}; optional {@link #setFormat}, {@link #setInitialConfiguration} (does what
 * {@link ConfigureCommand} does right after init, with the same code) and {@link #setOptions} (open options).
 *
 * @apiNote Format: without {@link #setFormat}, the {@code RepositoryFormat} is built from the {@code format.*} values of the
 * effective global configuration given by the {@code OpenOptions} environment ({@code configOverride}, {@code HGRCPATH} in
 * {@code environmentVariables}, system and user hgrc). A wrong value ({@code format.usestore=maybe}) gives
 * {@code HgRepositoryException(CONFIG)}; a key that would create a pending format gives
 * {@code HgRejectedException(UNSUPPORTED_OPTION)}; both occur before anything is created. With {@code setFormat} only that object
 * is used and {@code format.*} settings are not read.
 * @apiNote Side effects: no hooks run ({@code pre-init} and {@code post-init} are unsupported) and no {@code .hg/hgrc} is written
 * (use {@code setInitialConfiguration} or {@code configure()}). No transaction, undo or lock file remains.
 * @apiNote Failure: only what this call created is removed and the exception is thrown; the application's directory is never
 * removed. {@code .hg} already present (empty directory, file or symlink included) or a half-made {@code .hg} gives
 * {@code HgRepositoryException(ALREADY_EXISTS)}; a pending format or an incompatible combination (store off with fncache on)
 * gives {@code HgRejectedException(UNSUPPORTED_OPTION)} before anything is created; a target that is a file or lacks permission
 * gives {@code HgRepositoryException(IO)}; bad {@code format.*} values give {@code CONFIG} before anything is created. For retry
 * logic, look at {@code status()} of {@code Hg.inspect(dir)}. Cancellation and deadlines are not accepted (short operation).
 */
public interface InitCommand extends HgCommand<Hg> {

    /**
     * Sets the directory to create (required).
     *
     * @param directory target directory; missing parents are created
     * @return this command
     * @apiNote On failure only the {@code .hg} and the folders created by this call (parents included) are removed; pre-existing
     * folders stay. An empty path ({@code Path.of("")}) throws {@code IllegalArgumentException} (Mercurial itself fails on an empty
     * path; it is not taken as the current directory).
     */
    InitCommand setDirectory(Path directory);

    /**
     * Sets the repository format.
     *
     * @param format format; when given, {@code format.*} settings are not read; by default it is built from the settings
     * @return this command
     */
    InitCommand setFormat(RepositoryFormat format);

    /**
     * Sets server features to write to {@code .hg/hgrc} right after creation.
     *
     * @param features options; default none written
     * @return this command
     */
    InitCommand setInitialConfiguration(ServerFeatures features);

    /**
     * Sets the options used to open the new repository.
     *
     * @param options environment, display name and scope
     * @return this command
     */
    InitCommand setOptions(OpenOptions options);

    @Override
    Hg call() throws HgRepositoryException, HgRejectedException;
}
