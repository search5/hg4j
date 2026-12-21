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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.common.TextDecoding;
import io.github.search5.hg4j.spi.HgEvent;
import java.util.Map;

/**
 * Emits {@code WARNING} events when a repository is opened and its configuration contains something this library ignores or
 * cannot honor.
 *
 * <p>All cases continue normally. Each event carries the attributes {@code kind} (warning kind) and {@code key}
 * (configuration key name); configuration values are never put into messages or attributes because they may contain paths or
 * secrets.
 * <ul>
 *   <li>{@code kind=ignored-config}: a key that is read and ignored is set ({@code ui.ssh},
 *       {@code clone-bundles.upload-command}, {@code clone-bundles.delete-command}), or {@code server.view} is not
 *       {@code served}.</li>
 *   <li>{@code kind=extension-failed}: an enabled extension in {@code [extensions]} could not be loaded (unknown to this
 *       library, a Python extension, or a value that is a file path). The attribute is
 *       {@code key=extensions.<name>}. If the extension is {@code required}, opening fails instead of warning.</li>
 *   <li>{@code kind=unknown-charset}: {@code ui.fallbackencoding} names a charset that is not known.</li>
 * </ul>
 */
public final class OpenNotices {
    private OpenNotices() {}

    private static final String[][] IGNORED = {
        {"ui", "ssh"}, {"clone-bundles", "upload-command"}, {"clone-bundles", "delete-command"},
    };

    /**
     * Emits the warnings for the given repository.
     *
     * @param repo repository being opened
     * @throws io.github.search5.hg4j.internal.error.RepoFormatException if a {@code required} extension cannot be loaded
     */
    public static void announce(OpenRepo repo) throws io.github.search5.hg4j.internal.error.RepoFormatException {
        var cfg = repo.config();
        // Unknown or unsupported extensions (Python extensions, file-path values) only warn. A failed extension that is required
        // makes resolve() throw here, which fails the open. The name is a config key; the value (a path) is never reported.
        for (String name : io.github.search5.hg4j.internal.config.Extensions.resolve(cfg.toConfigSet()).failed()) {
            repo.notifyEvent(HgEvent.Kind.WARNING, null, "failed to import extension \"" + name + "\"; continuing without it",
                    Map.of("kind", "extension-failed", "key", "extensions." + name));
        }
        for (String[] k : IGNORED) {
            String v = cfg.get(k[0], k[1]);
            if (v != null && !v.isBlank()) {
                ignored(repo, k[0] + "." + k[1]);
            }
        }
        String view = cfg.get("server", "view");
        if (view != null && !view.isBlank() && !view.strip().equals("served")) {
            ignored(repo, "server.view");
        }
        TextDecoding.fallbackCharset(cfg.get("ui", "fallbackencoding"), message -> repo.notifyEvent(HgEvent.Kind.WARNING, null, message,
                Map.of("kind", "unknown-charset", "key", "ui.fallbackencoding")));
    }

    private static void ignored(OpenRepo repo, String key) {
        repo.notifyEvent(HgEvent.Kind.WARNING, null, "ignored a configuration key that this library does not use",
                Map.of("kind", "ignored-config", "key", key));
    }
}
