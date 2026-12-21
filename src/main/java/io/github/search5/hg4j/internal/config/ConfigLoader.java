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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import org.jspecify.annotations.Nullable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides which configuration files are read, in which order, and which of them are trusted.
 *
 * <p>The system and user files come first (the list differs between Unix-like systems and Windows), then the repository's
 * {@code .hg/hgrc} and {@code .hg/hgrc-not-shared}; for a share-safe share the source repository's {@code .hg/hgrc} is read
 * before them. A later file overrides an earlier one.
 *
 * @apiNote Environment variables are looked up only in the map passed in, never in the process environment. Repository files of
 *     an untrusted owner are ignored as a whole (see {@link Result#untrustedFiles()}), but the names of the hooks they define
 *     are remembered so that the hook runner can report hooks that did not run. A repository file that exists but cannot be
 *     read fails with kind {@code CONFIG} instead of being skipped, so that access control and hook settings cannot silently
 *     vanish. Top-level files that are missing or unreadable are skipped. {@code HGRCSKIPREPO} in the map suppresses all
 *     repository files. Stateless and thread safe.
 */
public final class ConfigLoader {
    /** System configuration directory on Unix-like systems; the {@code etc} next to an installation is not read. */
    static final String SYSTEM_DIR = "/etc/mercurial";

    private ConfigLoader() {}

    /**
     * The outcome of loading.
     *
     * @param config the merged settings
     * @param warnings the "not trusting file" notices, with full paths
     * @param untrustedFiles the names (no directories) of the ignored repository files
     */
    public record Result(ConfigSet config, List<String> warnings, List<String> untrustedFiles) {}

    /**
     * Loads the configuration.
     *
     * @param env the variables: {@code HGRCPATH}, {@code HGRCSKIPREPO}, {@code HOME}, {@code XDG_CONFIG_HOME}, on Windows
     *     {@code USERPROFILE} and {@code PROGRAMDATA}, and the variables used inside {@code %include} paths
     * @param repoRoot the repository directory (containing {@code .hg}), or {@code null} to read no repository file
     * @return the settings, the trust warnings and the ignored files
     * @throws RepoFormatException with kind {@code CONFIG} on a syntax error, a limit violation, or an unreadable repository file
     */
    public static Result load(Map<String, String> env, @Nullable Path repoRoot) throws RepoFormatException {
        return load(env, repoRoot, ConfigPaths::passwdHome);
    }

    /** Variant of {@link #load(Map, Path)} with application overrides; the overrides win also for the trust lists and {@code ui.report_untrusted}. */
    static Result load(Map<String, String> env, @Nullable Path repoRoot, Map<String, Map<String, String>> overrides)
            throws RepoFormatException {
        return load(env, repoRoot, ConfigPaths::passwdHome, java.io.File.pathSeparatorChar == ';', overrides);
    }

    /**
     * Expands {@code $X}, {@code ${X}} and a leading {@code ~} in one setting value, using the given variables.
     *
     * @param value the text
     * @param env the variables; unknown ones stay as written
     * @return the expanded text
     */
    public static String expandValue(String value, Map<String, String> env) {
        return ConfigPaths.expand(value, env, ConfigPaths::passwdHome);
    }

    /**
     * Variant of {@link #load(Map, Path)} with a separate lookup for the home of {@code ~user}.
     *
     * @param env the variables, as for {@link #load(Map, Path)}
     * @param repoRoot the repository directory, or {@code null}
     * @param homeOf maps a user name to a home directory, or {@code null} when unknown (that {@code ~user} is then not expanded)
     * @return the settings, the trust warnings and the ignored files
     * @throws RepoFormatException with kind {@code CONFIG} on a syntax error, a limit violation, or an unreadable repository file
     */
    public static Result load(Map<String, String> env, @Nullable Path repoRoot, java.util.function.Function<String, @Nullable String> homeOf)
            throws RepoFormatException {
        return load(env, repoRoot, homeOf, java.io.File.pathSeparatorChar == ';');
    }

    /** Variant with a replaceable operating system; with {@code windows} the variable names are case insensitive. */
    static Result load(Map<String, String> variables, @Nullable Path repoRoot, java.util.function.Function<String, @Nullable String> homeOf,
            boolean windows) throws RepoFormatException {
        return load(variables, repoRoot, homeOf, windows, Map.of());
    }

    private static Result load(Map<String, String> variables, @Nullable Path repoRoot,
            java.util.function.Function<String, @Nullable String> homeOf, boolean windows, Map<String, Map<String, String>> overrides)
            throws RepoFormatException {
        Map<String, String> env = variables;
        if (windows) {
            env = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            env.putAll(variables);
        }
        ConfigSet set = new ConfigSet();
        ConfigFileReader reader = new ConfigFileReader(set, env, homeOf);
        for (Path p : environmentFiles(env, homeOf, windows)) {
            reader.readTopLevel(p);
        }
        ConfigSet trustRules = trustRules(set, overrides);
        boolean reportUntrusted = new Trust(trustRules).reportUntrusted(); // a malformed value is a configuration error, as in Mercurial
        List<String> warnings = new ArrayList<>();
        List<String> untrustedFiles = new ArrayList<>();
        if (repoRoot != null && !env.containsKey("HGRCSKIPREPO")) {
            Path hg = repoRoot.resolve(".hg");
            Trust trust = new Trust(trustRules); // only values from before any repository file was read
            for (Path p : repositoryFiles(hg)) {
                if (!present(p)) {
                    continue;
                }
                String untrusted = trust.untrustedWarning(p);
                if (untrusted == null) {
                    reader.readRepositoryFile(p);
                } else {
                    collectUntrustedHooks(set, p, env, homeOf);
                    if (reportUntrusted) {
                        warnings.add(untrusted);
                        untrustedFiles.add(p.getFileName().toString()); // the application sees the file name only, no path
                    }
                }
            }
        }
        return new Result(set, warnings, untrustedFiles);
    }

    /**
     * Remembers the names under {@code [hooks]} defined in an untrusted file.
     *
     * @implNote The values are never used; only the names go to the hook runner, which then reports that a hook did not run
     *     (Mercurial 7.2 aborts for a pre-hook and warns for a post-hook). A syntax error in that file is not an error.
     */
    private static void collectUntrustedHooks(ConfigSet into, Path file, Map<String, String> env,
            java.util.function.Function<String, @Nullable String> homeOf) {
        ConfigSet scratch = new ConfigSet();
        try {
            new ConfigFileReader(scratch, env, homeOf).readTopLevel(file);
        } catch (RepoFormatException | RuntimeException e) {
            return; // unreadable: the names are unknown too
        }
        for (String name : scratch.names("hooks")) {
            into.addUntrustedHook(name);
        }
    }

    /** The values the trust decision looks at: a copy of the lists read so far from the environment-side files, with the application overrides on top. */
    private static ConfigSet trustRules(ConfigSet read, Map<String, Map<String, String>> overrides) {
        ConfigSet rules = new ConfigSet();
        for (String[] key : new String[][] {{"trusted", "users"}, {"trusted", "groups"}, {"ui", "report_untrusted"}}) {
            Map<String, String> over = overrides.get(key[0]);
            String v = over != null && over.containsKey(key[1]) ? over.get(key[1]) : read.get(key[0], key[1]);
            if (v != null) {
                rules.set(key[0], key[1], v);
            }
        }
        return rules;
    }

    /**
     * Tells whether the repository configuration file exists; false when it does not.
     *
     * @throws RepoFormatException with kind {@code CONFIG} when it exists but cannot be read (permission, a directory, a file in the
     *     middle of the path), so that access control and hook settings do not vanish silently
     */
    private static boolean present(Path file) throws RepoFormatException {
        try {
            if (Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class).isRegularFile() && Files.isReadable(file)) {
                return true;
            }
        } catch (java.nio.file.NoSuchFileException e) {
            return false;
        } catch (java.io.IOException e) {
            // not even knowing whether it exists also counts as unreadable
        }
        throw new RepoFormatException(HgErrorKind.CONFIG, "config error: cannot read the repository config file " + file.getFileName());
    }

    /** Returns the {@code HGRCPATH} list when it is set, otherwise the system and user files of the operating system. */
    private static List<Path> environmentFiles(Map<String, String> env, java.util.function.Function<String, @Nullable String> homeOf,
            boolean windows) {
        List<Path> out = new ArrayList<>();
        String rcPath = env.get("HGRCPATH");
        if (rcPath != null) {
            for (String item : rcItems(rcPath, windows)) {
                try {
                    addItem(out, Path.of(ConfigPaths.expand(item, env, homeOf)));
                } catch (java.nio.file.InvalidPathException e) {
                    // an item that cannot be a file name (NUL and the like) is the same as no item
                }
            }
        } else if (windows) {
            addWindowsDefaults(out, env);
        } else {
            addUnixDefaults(out, env, homeOf);
        }
        return out;
    }

    private static void addUnixDefaults(List<Path> out, Map<String, String> env, java.util.function.Function<String, @Nullable String> homeOf) {
        addItem(out, Path.of(SYSTEM_DIR, "hgrc"));
        addItem(out, Path.of(SYSTEM_DIR, "hgrc.d"));
        String home = ConfigPaths.home(env, homeOf);
        if (home != null) {
            addItem(out, Path.of(home, ".hgrc"));
        }
        String xdg = env.get("XDG_CONFIG_HOME");
        Path xdgDir = xdg != null && !xdg.isEmpty() ? Path.of(xdg) : home != null ? Path.of(home, ".config") : null;
        if (xdgDir != null) {
            addItem(out, xdgDir.resolve("hg").resolve("hgrc"));
        }
    }

    /** Windows defaults. The registry and the installation directory are not read. */
    private static void addWindowsDefaults(List<Path> out, Map<String, String> env) {
        String programData = env.get("PROGRAMDATA");
        if (programData != null && !programData.isEmpty()) {
            Path system = Path.of(programData, "Mercurial");
            addItem(out, system.resolve("hgrc"));
            addItem(out, system.resolve("Mercurial.ini"));
            addItem(out, system.resolve("hgrc.d"));
        }
        for (String variable : List.of("USERPROFILE", "HOME")) {
            String dir = env.get(variable);
            if (dir != null && !dir.isEmpty()) {
                addItem(out, Path.of(dir, ".hgrc"));
                addItem(out, Path.of(dir, "Mercurial.ini"));
            }
        }
    }

    /** The non-empty items of {@code HGRCPATH}; the separator is {@code :}, on Windows {@code ;}. */
    static List<String> rcItems(String rcPath, boolean windows) {
        return Arrays.stream(rcPath.split(windows ? ";" : ":", -1)).filter(i -> !i.isEmpty()).toList();
    }

    /** Adds a directory's regular {@code *.rc} files in byte order of their names, or the file itself when it is not a directory. */
    private static void addItem(List<Path> out, Path item) {
        if (!Files.isDirectory(item)) {
            out.add(item);
            return;
        }
        List<Path> rc = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(item, "*.rc")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    rc.add(p);
                }
            }
        } catch (IOException e) {
            return; // an unreadable directory is treated as absent
        }
        rc.sort((a, b) -> Arrays.compareUnsigned(bytes(a), bytes(b)));
        out.addAll(rc);
    }

    private static byte[] bytes(Path p) {
        return p.getFileName().toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Lists the repository files in reading order: for a share-safe share the source's {@code hgrc} first, then its own {@code hgrc} and {@code hgrc-not-shared}. */
    private static List<Path> repositoryFiles(Path hg) {
        List<Path> out = new ArrayList<>();
        Set<String> requires = readLines(hg.resolve("requires"));
        if (requires.contains("share-safe") && (requires.contains("shared") || requires.contains("relshared"))) {
            List<String> sp = new ArrayList<>(readLines(hg.resolve("sharedpath")));
            if (!sp.isEmpty()) {
                Path src = requires.contains("relshared") ? hg.resolve(sp.get(0)) : Path.of(sp.get(0));
                out.add(src.normalize().resolve("hgrc"));
            }
        }
        out.add(hg.resolve("hgrc"));
        out.add(hg.resolve("hgrc-not-shared"));
        return out;
    }

    private static Set<String> readLines(Path file) {
        Set<String> out = new java.util.LinkedHashSet<>();
        try {
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String t = l.strip();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
        } catch (IOException e) {
            // absent: empty list
        }
        return out;
    }
}
