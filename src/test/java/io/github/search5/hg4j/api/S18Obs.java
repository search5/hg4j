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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.NodeId;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** S18 test helper: appends markers to, or rewrites, an obsstore (version 1) directly, for scenes that hg itself cannot produce. */
final class S18Obs {
    record Rec(NodeId precursor, List<NodeId> successors, int flags, double time) {
        static Rec of(NodeId p, double time, NodeId... s) {
            return new Rec(p, List.of(s), 0, time);
        }
    }

    private S18Obs() {}

    private static byte[] encode(Rec r) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(body);
        d.writeDouble(r.time());
        d.writeShort(0);
        d.writeShort(r.flags());
        d.writeByte(r.successors().size());
        d.writeByte(3); // parents are not recorded
        d.writeByte(0);
        d.write(r.precursor().toBytes());
        for (NodeId s : r.successors()) {
            d.write(s.toBytes());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream o = new DataOutputStream(out);
        o.writeInt(body.size() + 4);
        o.write(body.toByteArray());
        return out.toByteArray();
    }

    /** Appends the markers to the existing obsstore, creating it first if it is missing. */
    static void append(Path repo, List<Rec> recs) throws Exception {
        Path f = repo.resolve(".hg/store/obsstore");
        boolean fresh = !Files.exists(f) || Files.size(f) < 1;
        try (var out = Files.newOutputStream(f, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            if (fresh) {
                out.write(1);
            }
            for (Rec r : recs) {
                out.write(encode(r));
            }
        }
    }

    /** Replaces the obsstore with exactly the given markers. */
    static void replace(Path repo, List<Rec> recs) throws Exception {
        Files.deleteIfExists(repo.resolve(".hg/store/obsstore"));
        append(repo, recs);
    }

    /** Appends a bookmark with the given name. */
    static void bookmark(Path repo, NodeId node, String name) throws Exception {
        Files.writeString(repo.resolve(".hg/bookmarks"), node.toHex() + " " + name + "\n", StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }
}
