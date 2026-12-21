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
package io.github.search5.hg4j.internal.clonebundle;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.IOException;
import java.util.Map;

/**
 * Entry point that schedules the clone bundle check after a write. It is shared by the {@code Hg} handle and by the
 * repositories the wire server opens for each request. Stateless and thread-safe.
 */
public final class CloneBundleCheck {
    private CloneBundleCheck() {}

    /**
     * Starts the asynchronous clone bundle check after a successful write, when {@code clone-bundles.auto-generate.on-change}
     * is true. Every write command reaches this from one place, {@code OpenRepo.markWritten}. Does nothing when the setting is
     * off. Without a publish callback, bundles are only served inline.
     *
     * @param repo the repository that was just written
     * @apiNote The write call is not delayed: the check runs separately on the environment's callback executor. A failure never
     *     changes the repository or the result of the write; it only raises a {@code HgEvent.Kind.WARNING} event whose
     *     {@code reason} attribute is {@code publish-failed}, {@code already-running}, {@code rejected} (a configuration
     *     error such as an unsupported format or a wrong URL template) or {@code failed}. A problem reading the
     *     configuration, or an executor that refuses the task, silently skips the check.
     */
    public static void schedule(OpenRepo repo) {
        try {
            var cfg = repo.config();
            if (!cfg.getBoolean("clone-bundles", "auto-generate.on-change", false)) {
                return;
            }
            var env = repo.environment();
            env.callbackExecutor().execute(() -> {
                try {
                    var result = io.github.search5.hg4j.internal.clonebundle.CloneBundleRefresher.refresh(repo, env.cloneBundlePublisher(),
                            "repository");
                    for (var skip : result.skipped()) {
                        // "up to date" and "empty repository" are not warnings
                        switch (skip.reason()) {
                            case PUBLISH_FAILED -> warn(repo, "clone bundle publish callback failed", skip.format(), "publish-failed");
                            case ALREADY_RUNNING -> warn(repo, "clone bundle check skipped: another check is running", skip.format(),
                                    "already-running");
                            default -> { }
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    if (e instanceof io.github.search5.hg4j.internal.txn.TxnException t && t.kind() == HgErrorKind.USAGE) {
                        // rejected because of a configuration error (unsupported format, wrong url-template)
                        warn(repo, "clone bundle check rejected: " + t.getMessage(), null, "rejected");
                        return;
                    }
                    warn(repo, "clone bundle check failed: " + e.getClass().getSimpleName(), null, "failed");
                }
            });
        } catch (HgRepositoryException | RuntimeException e) {
            // configuration unreadable or executor refused the task: no check
        }
    }

    /** Raises the warning event. {@code format} is set only when the format name is known (not for a rejection caused by a wrong setting). */
    private static void warn(OpenRepo repo, String message, @org.jspecify.annotations.Nullable String format, String reason) {
        Map<String, String> attributes = format == null ? Map.of("source", "clonebundles", "reason", reason)
                : Map.of("source", "clonebundles", "reason", reason, "format", format);
        repo.notifyEvent(io.github.search5.hg4j.spi.HgEvent.Kind.WARNING, null, message, attributes);
    }
}
