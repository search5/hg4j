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
package io.github.search5.hg4j.internal.config;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import org.jspecify.annotations.Nullable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Decides whether a repository configuration file is trusted.
 *
 * <p>A file (the target, for a symbolic link) is not used at all when its owner is neither the current process user nor listed in
 * {@code [trusted] users}, and its group is not listed in {@code [trusted] groups}. A {@code *} entry trusts everyone.
 *
 * @implNote The two lists are read from the configuration loaded so far, which was not subject to ownership checks.
 *     Where POSIX file attributes are unavailable nothing is checked and every file is trusted.
 */
final class Trust {
    private final ConfigSet so;

    Trust(ConfigSet readSoFar) {
        this.so = readSoFar;
    }

    /** Reads {@code ui.report_untrusted} (default true). A value that is not a boolean is a configuration error, as in Mercurial 7.2, where every command then fails. */
    boolean reportUntrusted() throws RepoFormatException {
        String v = so.get("ui", "report_untrusted");
        return v == null || ConfigValues.parseBool("ui", "report_untrusted", v);
    }

    /** Returns the warning text when the file is not trusted, or {@code null} when it is trusted. */
    @Nullable String untrustedWarning(Path file) {
        String owner;
        String group;
        try {
            owner = Files.getOwner(file).getName();
            group = Files.readAttributes(file, java.nio.file.attribute.PosixFileAttributes.class).group().getName();
        } catch (IOException | UnsupportedOperationException e) {
            return null; // owner unknown (not POSIX): do not check
        }
        if (owner.equals(currentUser())) {
            return null;
        }
        List<String> users = list("users");
        List<String> groups = list("groups");
        if (users.contains("*") || users.contains(owner) || groups.contains("*") || groups.contains(group)) {
            return null;
        }
        return "not trusting file " + file + " from untrusted user " + owner + ", group " + group;
    }

    private List<String> list(String name) {
        String v = so.get("trusted", name);
        return v == null ? List.of() : ConfigValues.parseList(v);
    }

    private static String currentUser() {
        try {
            return Files.getOwner(Path.of("/proc/self")).getName();
        } catch (IOException | RuntimeException e) {
            return System.getProperty("user.name", "");
        }
    }
}
