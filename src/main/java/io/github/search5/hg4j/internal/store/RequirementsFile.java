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
package io.github.search5.hg4j.internal.store;

import io.github.search5.hg4j.internal.common.ReplacementFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Writes changes to the repository requirements file.
 *
 * <p>{@link #add} appends one name and keeps every existing line unchanged; the file is written to a temporary file and
 * renamed into place. Nothing happens when the name is already present. The target is {@code store/requires} of the
 * store owner for a {@code share-safe} repository, otherwise the opened repository's own {@code requires}. The
 * {@code requires} of a share source is not touched, which matches Mercurial 7.2.
 *
 * @apiNote The caller must hold the repository lock (the write transaction does). Mercurial 7.2 loses the whole
 *     file when it adds a requirement in an old layout without {@code store}; this class preserves the existing lines
 *     instead. Readers such as {@code FileContents.isLfs} interpret an external-storage revision as LFS only when the opened repository's own
 *     requirements contain {@code lfs}, so opening the share source directly does not resolve those revisions.
 * @implNote The replacement file is created next to the target with a random {@code .tmp-} suffix, receives the old file's
 *     permissions, gets a modification time raised past the old one, and is moved with an atomic rename (falling back to a
 *     replacing move when atomic moves are unsupported).
 */
public final class RequirementsFile {
    private static final SecureRandom RANDOM = new SecureRandom();

    private RequirementsFile() {}

    /**
     * Adds a requirement line and updates the open layout.
     *
     * @param layout the repository layout whose requirement file is changed
     * @param requirement the name, matching {@code [A-Za-z0-9][A-Za-z0-9._-]*}
     * @return {@code true} when the file changed; {@code false} when the name was already listed
     * @throws IOException on I/O failure while reading or replacing the file
     * @throws IllegalArgumentException when the name is malformed
     * @implNote The new line is inserted at its sorted position when the existing lines are sorted; otherwise it is
     *     appended at the end. The open layout is updated even when the file already listed the name.
     */
    public static boolean add(RepoLayout layout, String requirement) throws IOException {
        if (!requirement.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("malformed requirement name");
        }
        boolean changed;
        if (layout.has("share-safe")) {
            changed = addTo(layout.storeOwnerHgDir().resolve("store").resolve("requires"), requirement);
        } else {
            changed = addTo(layout.hgDir().resolve("requires"), requirement);
        }
        layout.noteRequirementAdded(requirement);
        return changed;
    }

    /**
     * Adapts the requirements to the files received by a stream clone: every name in {@code formatNames} is removed and
     * the names in {@code streamReqs} are added. Other requirements ({@code store}, {@code fncache}, {@code dotencode},
     * {@code share-safe} and so on) stay.
     *
     * @param layout the repository layout; the file chosen is the same as for {@link #add}
     * @param formatNames the format requirement names to remove from the file and from the open set
     * @param streamReqs the requirement names sent by the stream, added to both
     * @return the previous requirement set, to pass to {@link #restoreInMemory}
     * @throws IOException on I/O failure while reading or replacing the file
     * @throws IllegalArgumentException when a name in {@code streamReqs} is malformed
     * @apiNote The caller holds the repository lock and the transaction's backup of {@code requires}, and filters out
     *     formats that the source of a share does not declare.
     * @implNote The file is rewritten as sorted, deduplicated lines; empty lines are dropped. A missing file counts as
     *     empty.
     */
    public static Set<String> replaceFormat(RepoLayout layout, Set<String> formatNames, Set<String> streamReqs) throws IOException {
        for (String r : streamReqs) {
            if (!r.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
                throw new IllegalArgumentException("malformed requirement name");
            }
        }
        Set<String> old = new java.util.TreeSet<>(layout.requirements());
        Path file = layout.has("share-safe") ? layout.storeOwnerHgDir().resolve("store").resolve("requires")
                : layout.hgDir().resolve("requires");
        List<String> lines = new ArrayList<>();
        for (String l : new String(readOrEmpty(file), StandardCharsets.ISO_8859_1).split("\n", -1)) {
            if (!l.isEmpty() && !formatNames.contains(l)) {
                lines.add(l);
            }
        }
        lines.addAll(streamReqs);
        java.util.Collections.sort(lines);
        write(file, (String.join("\n", new java.util.TreeSet<>(lines)) + "\n").getBytes(StandardCharsets.ISO_8859_1));
        Set<String> next = new java.util.TreeSet<>(old);
        next.removeAll(formatNames);
        next.addAll(streamReqs);
        layout.setRequirements(next);
        return old;
    }

    /**
     * Restores only the open layout's requirement set; the file is restored by the transaction from its backup copy.
     *
     * @param layout the repository layout
     * @param old the set returned by {@link #replaceFormat}
     */
    public static void restoreInMemory(RepoLayout layout, Set<String> old) {
        layout.setRequirements(old);
    }

    private static byte[] readOrEmpty(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return new byte[0];
        }
    }

    private static void write(Path file, byte[] out) throws IOException {
        byte[] r = new byte[8];
        RANDOM.nextBytes(r);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp-" + HexFormat.of().formatHex(r));
        try {
            Files.write(tmp, out);
            try {
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(file));
            } catch (NoSuchFileException | UnsupportedOperationException e) {
                // new file or no POSIX permissions: default permissions
            }
            ReplacementFiles.raiseMtime(tmp, file);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static boolean addTo(Path file, String name) throws IOException {
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            raw = new byte[0];
        }
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        List<String> lines = new ArrayList<>();
        if (!text.isEmpty()) {
            for (String l : text.split("\n", -1)) {
                lines.add(l);
            }
            if (lines.get(lines.size() - 1).isEmpty()) {
                lines.remove(lines.size() - 1);
            }
        }
        for (String l : lines) {
            if (l.equals(name)) {
                return false;
            }
        }
        boolean sorted = true;
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i - 1).compareTo(lines.get(i)) > 0) {
                sorted = false;
                break;
            }
        }
        int at = lines.size();
        if (sorted) {
            at = 0;
            while (at < lines.size() && lines.get(at).compareTo(name) < 0) {
                at++;
            }
        }
        lines.add(at, name);
        byte[] out = (String.join("\n", lines) + "\n").getBytes(StandardCharsets.ISO_8859_1);
        byte[] r = new byte[8];
        RANDOM.nextBytes(r);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp-" + HexFormat.of().formatHex(r));
        try {
            Files.write(tmp, out);
            try {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
                Files.setPosixFilePermissions(tmp, perms);
            } catch (NoSuchFileException | UnsupportedOperationException e) {
                // new file or no POSIX permissions: default permissions
            }
            ReplacementFiles.raiseMtime(tmp, file);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        return true;
    }
}
