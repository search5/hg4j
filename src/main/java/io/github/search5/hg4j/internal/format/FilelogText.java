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
package io.github.search5.hg4j.internal.format;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Builds the text stored in a filelog revision: the file content, preceded by a metadata header when needed.
 *
 * <p>The header is {@code \1\n}, one {@code key: value} line per metadata entry, and {@code \1\n}. It is needed when
 * there is any metadata, or when the content itself begins with {@code \1\n} (so that the content is not mistaken for a
 * header). Stateless and thread safe.
 */
public final class FilelogText {
    private FilelogText() {}

    /**
     * Builds the stored text, always as a new array.
     *
     * @param meta the metadata entries; written in key order (unsigned bytes)
     * @param content the file content
     * @return the header followed by the content, or a copy of the content when no header is needed
     */
    public static byte[] build(List<ExtraEntry> meta, byte[] content) {
        byte[] head = header(meta, content);
        if (head.length == 0) {
            return content.clone();
        }
        return join(head, content);
    }

    /**
     * Builds the same text as {@link #build}, but returns {@code content} itself when no header is needed, which saves a
     * copy of large content.
     *
     * @param meta the metadata entries
     * @param content the file content
     * @return the stored text; may be the same array as {@code content}
     * @apiNote The caller must not modify the returned array, nor {@code content}, while the result is in use.
     */
    public static byte[] buildShared(List<ExtraEntry> meta, byte[] content) {
        byte[] head = header(meta, content);
        return head.length == 0 ? content : join(head, content);
    }

    /**
     * Returns the header of the stored text, or an empty array when none is needed.
     *
     * @param meta the metadata entries
     * @param content the file content; only its first two bytes are inspected
     * @return the header bytes
     * @implNote A node is the hash of the header followed by the content, so a caller can hash both parts without building
     *     the combined text.
     */
    public static byte[] header(List<ExtraEntry> meta, byte[] content) {
        return header(meta, content.length >= 2 && content[0] == 1 && content[1] == '\n');
    }

    /**
     * Returns the header for a caller that knows only whether the content starts with {@code \1\n}, so that the content
     * need not be in memory.
     *
     * @param meta the metadata entries
     * @param marker whether the content begins with {@code \1\n}
     * @return the header bytes; empty when {@code meta} is empty and {@code marker} is {@code false}
     */
    public static byte[] header(List<ExtraEntry> meta, boolean marker) {
        if (meta.isEmpty() && !marker) {
            return new byte[0];
        }
        List<ExtraEntry> sorted = new ArrayList<>(meta);
        sorted.sort(Comparator.comparing(ExtraEntry::key, Arrays::compareUnsigned));
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        out.writeBytes(new byte[] {1, '\n'});
        for (ExtraEntry e : sorted) {
            out.writeBytes(e.key());
            out.writeBytes(new byte[] {':', ' '});
            out.writeBytes(e.value());
            out.write('\n');
        }
        out.writeBytes(new byte[] {1, '\n'});
        return out.toByteArray();
    }

    private static byte[] join(byte[] head, byte[] content) {
        byte[] r = Arrays.copyOf(head, head.length + content.length);
        System.arraycopy(content, 0, r, head.length, content.length);
        return r;
    }
}
