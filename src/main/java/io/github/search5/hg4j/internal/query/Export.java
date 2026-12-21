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

import io.github.search5.hg4j.internal.diff.DiffDates;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

/** Builds the header of the {@code hg export} patch format; the diff body is produced by {@link Differ}. */
public final class Export {
    private Export() {}

    /**
     * Renders the export header for the changeset, from {@code # HG changeset patch} up to the blank line after the description.
     *
     * @param q query context
     * @param rev revision number
     * @return header bytes; the diff body follows directly
     * @throws IOException if the repository cannot be read
     */
    public static byte[] header(Query q, int rev) throws IOException {
        return header(q, rev, false);
    }

    /**
     * Renders the export header, optionally for a diff against the second parent.
     *
     * @param q query context
     * @param rev revision number
     * @param switchParent if {@code true} and the changeset is a merge, the two {@code # Parent} lines are swapped
     * @return header bytes
     * @throws IOException if the repository cannot be read
     * @implNote The {@code # Branch} line is omitted for the {@code default} branch. Matches the observed Mercurial 7.2 output
     *     for {@code export --switch-parent}.
     */
    public static byte[] header(Query q, int rev, boolean switchParent) throws IOException {
        Query.Info i = q.info(rev);
        HexFormat hex = HexFormat.of();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("# HG changeset patch\n# User ".getBytes(StandardCharsets.US_ASCII));
        out.write(i.user());
        out.write(("\n# Date " + i.time() + " " + i.tz() + "\n#      " + DiffDates.format(i.time(), i.tz()) + "\n")
                .getBytes(StandardCharsets.US_ASCII));
        if (!Arrays.equals(i.branchBytes(), "default".getBytes(StandardCharsets.US_ASCII))) {
            out.write("# Branch ".getBytes(StandardCharsets.US_ASCII));
            out.write(i.branchBytes());
            out.write('\n');
        }
        boolean merge = !Arrays.equals(i.p2(), Query.zeroNode());
        byte[] first = switchParent && merge ? i.p2() : i.p1();
        byte[] second = switchParent && merge ? i.p1() : i.p2();
        out.write(("# Node ID " + hex.formatHex(i.node()) + "\n# Parent  " + hex.formatHex(first) + "\n")
                .getBytes(StandardCharsets.US_ASCII));
        if (merge) {
            out.write(("# Parent  " + hex.formatHex(second) + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        out.write(i.description());
        out.write("\n\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }
}
