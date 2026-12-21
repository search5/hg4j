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

import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.CloneBundleRefreshResult;

/**
 * Runs a clone-bundle check now: generates bundles, maintains the manifest and calls the publish callback. Obtained with
 * {@code hg.cloneBundles()}.
 *
 * <p>Corresponds to Mercurial's {@code admin::clone-bundles-refresh} and is synchronous. The asynchronous check after a
 * successful write ({@code clone-bundles.auto-generate.on-change=true}) is not this command: the library runs it on the
 * environment's executor, so write calls are never delayed. The result {@code CloneBundleRefreshResult} lists what was created,
 * deleted and skipped, with reasons.
 *
 * @apiNote Enabling and formats: bundles are made only if the format list is non-empty (setting
 * {@code clone-bundles.auto-generate.formats}, or the formats chosen in {@code ServerFeatures} when the repository was created;
 * the setting wins). There is no default format: with an empty list nothing is made, even when automatic generation is switched on. Valid names are
 * {@code gzip-v2}, {@code zstd-v2}, {@code none-v2} and {@code bzip2-v2}; a wrong or unmakeable name (upper case,
 * {@code zstd-v1}) is rejected with {@code HgRejectedException(USAGE)} and the repository, manifest and {@code bundle-cache}
 * stay unchanged.
 * @apiNote When and what: decided by the number of visible changesets. A bundle is made when bundled/total is below
 * {@code clone-bundles.trigger.below-bundled-ratio} (0.95) or the difference reaches {@code trigger.revs} (1000), or at once for
 * the first bundle or a newly listed format. Only visible changesets are bundled (secret and hidden are excluded, stricter than
 * Mercurial). The repository lock is not held while bundling; a consistent snapshot is used and heap use is constant (streaming).
 * @apiNote Manifest and publishing: the manifest has one line per format, the latest bundle; older bundles of the same format
 * and bundles of formats removed from the settings are deleted from the manifest and disk. Files are written under a temporary
 * name and renamed into place. No external program is run: the settings {@code upload-command} and {@code delete-command} are
 * ignored (only a warning event is emitted). Instead the {@code CloneBundlePublisher} registered in the environment gets
 * {@code publish} for each completed bundle and {@code withdraw} for each bundle removed from the manifest, outside the
 * repository lock and transaction, never overlapping for one bundle. The callbacks run directly on the thread that runs the
 * check (to avoid a deadlock when the executor is busy): the calling thread for this command, and the environment's executor
 * thread for the asynchronous check after a write. A bundle is listed only
 * after the callback reports success, and {@code clone-bundles.url-template} is then required. With the callback path, a missing
 * or malformed template is rejected with {@code HgRejectedException(USAGE)} before any bundle is made, leaving repository,
 * manifest and files unchanged. Without a callback, or with {@code serve-inline=true}, bundles are only served inline. A failed
 * callback leaves the bundle unlisted, is retried at the next check and keeps an already advertised older bundle.
 * @apiNote Concurrency: if a check of the same repository is already running, this call does not wait and skips with
 * {@code ALREADY_RUNNING}. This call does wait for the publish callbacks of its own check to finish, so "created" in the result
 * means listed in the manifest; the check holds no repository lock, so push, pull and reads are not blocked. A
 * repository with no visible changeset is not an error: the result is an {@code EMPTY_REPOSITORY} skip.
 * @apiNote Cancellation and timeout: observed before each bundle is made and before the manifest changes, but not while a publish
 * callback runs (a callback already called cannot be undone). If cancellation is seen after the callback, the call ends with
 * {@code CANCELLED} (or {@code TIMEOUT} for a deadline) and the manifest is not written; bundles published in this check but not
 * listed are withdrawn with {@code withdraw} and their files deleted, so the external store keeps no unlisted bundle. If
 * withdrawing fails the file is kept and the next check calls {@code withdraw} again. The same applies to a check that ends with
 * another error.
 * @apiNote Asynchronous checks have no caller to receive errors, so rejections, callback failures and skips are reported as
 * {@code HgEvent.Kind.WARNING} to the {@code HgEventListener} (attributes {@code source=clonebundles}, {@code format},
 * {@code reason}), or to {@code System.Logger} when there is no listener.
 * @apiNote If {@code .hg/bundle-cache} is a symbolic link, the check refuses to write through it and fails with
 * {@code HgRejectedException(SYMLINK)}; nothing is written.
 * @apiNote Errors: {@code HgRejectedException(USAGE)}; {@code HgRepositoryException(IO | LOCKED)}; {@code HgCancelledException}.
 */
public interface CloneBundlesCommand extends HgCommand<CloneBundleRefreshResult>, CancellableCommand<CloneBundlesCommand> {

    @Override
    CloneBundleRefreshResult call() throws HgRepositoryException, HgRejectedException, HgCancelledException;
}
