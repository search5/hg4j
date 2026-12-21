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

import io.github.search5.hg4j.internal.common.ReplacementFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Edits lines of {@code .hg/hgrc}. Existing lines and comments stay as they are; only the lines of the changed keys are
 * touched. When every value is already the requested one, nothing is rewritten. The new content is completed in a temporary
 * file and put in place with a rename, so a reader sees either the old or the new file. Stateless and thread-safe as a class,
 * but it does no locking: concurrent edits of the same file by several callers can lose changes.
 *
 * @implNote The file is read and written as UTF-8 with {@code \n} line ends (a final line end is always written, and
 *     {@code \r\n} is not preserved). Indented lines continue the item above them and are replaced or removed with it. When a
 *     key occurs several times in the section, the last occurrence is replaced and earlier ones stay; removing a key removes
 *     all its occurrences. A new key goes after the last item of its section, or in a new section at the end of the file.
 */
public final class HgrcEditor {
    private HgrcEditor() {}

    /**
     * Change of one key.
     *
     * @param section the section name
     * @param name the key
     * @param value the new value, or {@code null} to remove the key
     */
    public record Edit(String section, String name, @Nullable String value) {}

    private static final Pattern SECTION = Pattern.compile("^\\[([^\\]]+)\\]\\s*$");
    private static final Pattern ITEM = Pattern.compile("^([^\\s=:\\[#;][^=:]*?)\\s*[=:]\\s*(.*)$");

    /**
     * Applies the changes in order.
     *
     * @param hgrc the file; it is created when missing
     * @param edits the changes
     * @return the keys ({@code section.name}) that really changed, without duplicates; the file is not touched when this is empty
     * @throws IOException when reading or writing fails
     */
    public static List<String> apply(Path hgrc, List<Edit> edits) throws IOException {
        List<String> lines = new ArrayList<>();
        try {
            lines.addAll(Files.readAllLines(hgrc, StandardCharsets.UTF_8));
        } catch (NoSuchFileException e) {
            // a missing file is created
        }
        List<String> changed = new ArrayList<>();
        for (Edit e : edits) {
            if (edit(lines, e)) {
                String key = e.section() + "." + e.name();
                if (!changed.contains(key)) {
                    changed.add(key);
                }
            }
        }
        if (changed.isEmpty()) {
            return changed;
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        Path tmp = ReplacementFiles.createFor(hgrc, hgrc.getParent(), "hgrc.", ".tmp");
        try {
            Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, hgrc, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return changed;
    }

    /** The position after the item at {@code at} and its indented continuation lines. */
    private static int itemEnd(List<String> lines, int at) {
        int i = at + 1;
        while (i < lines.size() && !lines.get(i).isEmpty() && Character.isWhitespace(lines.get(i).charAt(0))) {
            i++;
        }
        return i;
    }

    /** Applies one change to the line list and tells whether the list changed. */
    private static boolean edit(List<String> lines, Edit e) {
        String section = null;
        int lastItem = -1;
        int lastSectionLine = -1;
        List<int[]> matches = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            Matcher s = SECTION.matcher(l);
            if (s.matches()) {
                section = s.group(1);
                if (section.equals(e.section())) {
                    lastSectionLine = i;
                }
                continue;
            }
            if (e.section().equals(section)) {
                Matcher m = ITEM.matcher(l);
                if (m.matches()) {
                    int end = itemEnd(lines, i);
                    lastSectionLine = end - 1;
                    if (m.group(1).equals(e.name())) {
                        matches.add(new int[] {i, end});
                        lastItem = i;
                    }
                }
            }
        }
        if (e.value() == null) {
            for (int k = matches.size() - 1; k >= 0; k--) {
                int[] r = matches.get(k);
                for (int j = r[1] - 1; j >= r[0]; j--) {
                    lines.remove(j);
                }
            }
            return !matches.isEmpty();
        }
        String newLine = e.name() + " = " + e.value();
        if (lastItem >= 0) {
            int[] r = matches.get(matches.size() - 1);
            Matcher m = ITEM.matcher(lines.get(r[0]));
            m.matches();
            if (r[1] - r[0] == 1 && m.group(2).equals(e.value()) && matches.size() == 1) {
                return false;
            }
            for (int j = r[1] - 1; j > r[0]; j--) {
                lines.remove(j);
            }
            lines.set(r[0], newLine);
            return true;
        }
        if (lastSectionLine >= 0) {
            lines.add(lastSectionLine + 1, newLine);
        } else {
            if (!lines.isEmpty() && !lines.get(lines.size() - 1).isEmpty()) {
                lines.add("");
            }
            lines.add("[" + e.section() + "]");
            lines.add(newLine);
        }
        return true;
    }
}
