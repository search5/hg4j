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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Guards writes in the old layout without a store, where the repository path is used directly as the file name. On a file system
 * that folds case or normalizes names, two different paths could become one file. Before writing to an existing file, the guard
 * checks that the file really has this name, and refuses instead of overwriting or appending if not.
 *
 * @apiNote Folders below {@code data/} may differ in spelling: different files are not a collision, and a collision that reaches
 *     the same file through folders is checked by the separate {@code io.github.search5.hg4j.internal.txn.FlatNameGuard}, which
 *     {@code Transaction.file} calls (method {@code sharedThroughFolder}) by comparing with the names in the history and in the
 *     transaction and asking the file system. Encoded store names do not collide when
 *     folded, so this guard is not used for that layout. The refusal is {@link HgErrorKind#UNSUPPORTED_OPTION}.
 * @implNote Owned by the write object of one transaction; methods are synchronized. Folder listings are cached per folder
 *     (folded name to real names) and re-read once when the wanted name is missing.
 */
final class FlatNameGuard {
    /** Lists the entry names of a folder. */
    interface Lister {
        List<String> names(Path dir) throws IOException;
    }

    private final Path root;
    private final Lister lister;
    /** Per-folder listing (folded name to real names); re-read once when the wanted name is not found. */
    private final Map<Path, Map<String, List<String>>> listed = new HashMap<>();

    FlatNameGuard(Path root) {
        this(root, FlatNameGuard::list);
    }

    FlatNameGuard(Path root, Lister lister) {
        this.root = root;
        this.lister = lister;
    }

    /** Called before writing to {@code file} (below the root); a file that does not exist yet passes. */
    synchronized void check(Path file) throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        Path relative = root.relativize(file);
        Path data = root.resolve("data");
        Path dir = root;
        for (int i = 0; i < relative.getNameCount(); i++) {
            Path part = relative.getName(i);
            if (i < relative.getNameCount() - 1 && dir.startsWith(data)) {
                dir = dir.resolve(part);
                continue;
            }
            Path next = dir.resolve(part);
            String name = part.toString();
            List<String> same = names(dir, name);
            if (!same.contains(name)) {
                throw refusal();
            }
            for (String other : same) {
                if (!other.equals(name) && Files.exists(dir.resolve(other)) && Files.isSameFile(next, dir.resolve(other))) {
                    throw refusal();
                }
            }
            dir = next;
        }
    }

    private List<String> names(Path dir, String name) throws IOException {
        String key = fold(name);
        Map<String, List<String>> known = listed.get(dir);
        if (known == null || !known.getOrDefault(key, List.of()).contains(name)) {
            known = new HashMap<>();
            for (String n : lister.names(dir)) {
                known.computeIfAbsent(fold(n), k -> new ArrayList<>(1)).add(n);
            }
            listed.put(dir, known);
        }
        return known.getOrDefault(key, List.of());
    }

    private static String fold(String name) {
        return Normalizer.normalize(name.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
    }

    private static List<String> list(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            for (Path p : s) {
                out.add(String.valueOf(p.getFileName()));
            }
        }
        return out;
    }

    private static TxnException refusal() {
        return new TxnException(HgErrorKind.UNSUPPORTED_OPTION,
                "the file system cannot keep two files of the repository apart (their names differ only in case or form)");
    }
}
