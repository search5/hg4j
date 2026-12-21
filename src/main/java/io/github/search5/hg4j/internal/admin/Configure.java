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
package io.github.search5.hg4j.internal.admin;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.repo.Bundle1Access;
import io.github.search5.hg4j.repo.BundleFormat;
import io.github.search5.hg4j.repo.ConcurrentPushMode;
import io.github.search5.hg4j.repo.ServerFeatures;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Writes server feature options and arbitrary keys to {@code .hg/hgrc} atomically (through {@link HgrcEditor}). Keys and
 * values are validated first, and a failed validation changes nothing. Stateless and thread-safe.
 *
 * @apiNote Security: keys that the server never reads or that could run programs or alter output are refused, and so are
 *     names and values that could create another line or section in the file (line breaks, NUL, brackets, {@code =}, and
 *     the like). Refusals raise {@link RepoFormatException} of kind {@code USAGE}.
 */
public final class Configure {
    private Configure() {}

    /** Keys the server ignores (it never reads them); writing them is refused. */
    private static final Set<String> FORBIDDEN_KEYS = Set.of("ui.ssh", "clone-bundles.upload-command", "clone-bundles.delete-command",
            "ui.merge", "ui.editor", "ui.pager", "ui.formatted");
    private static final Set<String> FORBIDDEN_SECTIONS = Set.of("encode", "decode", "merge-tools", "pager");

    /**
     * Checks that a key may be written.
     *
     * @param section section name
     * @param name key name
     * @throws RepoFormatException of kind {@code USAGE} when the key is forbidden, empty, padded with white space, contains a
     *     line break, NUL, bracket, {@code =} or {@code :} in the wrong place, or would read as a comment
     */
    public static void checkKey(String section, String name) throws RepoFormatException {
        String key = section + "." + name;
        boolean bad = section.isBlank() || name.isBlank() || breaksLine(section) || breaksLine(name) || section.contains("]") || section.contains("[") || name.contains("=")
                || name.contains(":") || !name.equals(name.strip()) || !section.equals(section.strip())
                || name.startsWith("#") || name.startsWith(";") || name.startsWith("[");
        if (bad || FORBIDDEN_KEYS.contains(key) || FORBIDDEN_SECTIONS.contains(section)) {
            throw new RepoFormatException(HgErrorKind.USAGE, "this configuration key cannot be written");
        }
    }

    /** Text with a line break or NUL could create another line in the configuration file. */
    private static boolean breaksLine(String s) {
        return s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\0') >= 0;
    }

    /**
     * Checks that a value may be written.
     *
     * @param value the value
     * @throws RepoFormatException of kind {@code USAGE} when the value is not a single line
     */
    public static void checkValue(String value) throws RepoFormatException {
        if (breaksLine(value)) {
            throw new RepoFormatException(HgErrorKind.USAGE, "a configuration value must be a single line");
        }
    }

    private static String bool(boolean b) {
        return b ? "yes" : "no";
    }

    private static String format(BundleFormat f) {
        return f.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * Converts the items of {@code f} that are set into hgrc changes. Items that are {@code null} produce no change. An
     * extension that is switched on gets an empty-valued line in {@code [extensions]}; switched off, its line is removed.
     *
     * @param f the server features
     * @return the changes, in a fixed order
     */
    public static List<HgrcEditor.Edit> editsOf(ServerFeatures f) {
        List<HgrcEditor.Edit> e = new ArrayList<>();
        flag(e, "server", "uncompressed", f.streamClone());
        flag(e, "server", "uncompressedallowsecret", f.streamCloneAllowSecret());
        flag(e, "server", "preferuncompressed", f.preferStream());
        flag(e, "server", "disablefullbundle", f.disableFullBundle());
        extension(e, "clonebundles", f.cloneBundles());
        if (f.cloneBundleAutoGenerateFormats() != null) {
            e.add(new HgrcEditor.Edit("clone-bundles", "auto-generate.formats",
                    f.cloneBundleAutoGenerateFormats().stream().map(Configure::format).collect(Collectors.joining(","))));
        }
        extension(e, "lfs", f.lfs());
        text(e, "lfs", "track", f.lfsTrack());
        extension(e, "largefiles", f.largefiles());
        if (f.largefilesMinSizeMiB() != null) {
            e.add(new HgrcEditor.Edit("largefiles", "minsize", Integer.toString(f.largefilesMinSizeMiB())));
        }
        if (f.largefilesPatterns() != null) {
            e.add(new HgrcEditor.Edit("largefiles", "patterns", String.join(",", f.largefilesPatterns())));
        }
        flag(e, "phases", "publish", f.publishing());
        ConcurrentPushMode m = f.concurrentPushMode();
        if (m != null) {
            e.add(new HgrcEditor.Edit("server", "concurrent-push-mode", m == ConcurrentPushMode.STRICT ? "strict" : "check-related"));
        }
        bundle1(e, "bundle1", f.bundle1());
        bundle1(e, "bundle1gd", f.bundle1GeneralDelta());
        if (f.compressionEngines() != null) {
            e.add(new HgrcEditor.Edit("server", "compressionengines", String.join(",", f.compressionEngines())));
        }
        integer(e, "server", "zliblevel", f.zlibLevel());
        integer(e, "server", "zstdlevel", f.zstdLevel());
        integer(e, "storage", "revlog.zstd.level", f.revlogZstdLevel());
        return e;
    }

    private static void flag(List<HgrcEditor.Edit> e, String s, String n, @Nullable Boolean v) {
        if (v != null) {
            e.add(new HgrcEditor.Edit(s, n, bool(v)));
        }
    }

    private static void text(List<HgrcEditor.Edit> e, String s, String n, @Nullable String v) {
        if (v != null) {
            e.add(new HgrcEditor.Edit(s, n, v));
        }
    }

    private static void integer(List<HgrcEditor.Edit> e, String s, String n, @Nullable Integer v) {
        if (v != null) {
            e.add(new HgrcEditor.Edit(s, n, Integer.toString(v)));
        }
    }

    private static void extension(List<HgrcEditor.Edit> e, String name, @Nullable Boolean on) {
        if (on != null) {
            e.add(new HgrcEditor.Edit("extensions", name, on ? "" : null));
        }
    }

    private static void bundle1(List<HgrcEditor.Edit> e, String key, @Nullable Bundle1Access a) {
        if (a == null) {
            return;
        }
        flag(e, "server", key, a.enabled());
        flag(e, "server", key + ".push", a.push());
        flag(e, "server", key + ".pull", a.pull());
    }

    /**
     * Validates and writes the changes.
     *
     * @param hgrc the file
     * @param edits the changes
     * @return the keys that really changed (see {@link HgrcEditor#apply})
     * @throws RepoFormatException of kind {@code USAGE} when a key or value is refused; nothing is written then
     * @throws IOException when writing fails
     */
    public static List<String> write(Path hgrc, List<HgrcEditor.Edit> edits) throws IOException {
        for (HgrcEditor.Edit e : edits) {
            checkKey(e.section(), e.name());
            if (e.value() != null) {
                checkValue(e.value());
            }
        }
        return HgrcEditor.apply(hgrc, edits);
    }
}
