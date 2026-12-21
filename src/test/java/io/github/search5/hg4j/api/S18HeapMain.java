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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector.Rev;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.write.ObsMarkerCodec;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Helper for S18 RT-49: in a fresh JVM with {@code -Xmx256m}, runs successors and predecessors queries against an obsstore of 200,000 markers,
 * including a chain of 10,000 successors. Argument: the directory in which to create a new repository. On success it prints a line starting with {@code OK}.
 */
public final class S18HeapMain {
    private S18HeapMain() {}

    private static byte[] node(long n) {
        byte[] b = new byte[20];
        for (int i = 0; i < 8; i++) {
            b[19 - i] = (byte) (n >>> (8 * i));
        }
        b[0] = 0x66;
        return b;
    }

    private static byte[] enc(byte[] pre, byte[] succ) throws Exception {
        List<byte[][]> meta = Collections.singletonList(new byte[][] {"user".getBytes(StandardCharsets.ISO_8859_1), "u".getBytes(StandardCharsets.ISO_8859_1)});
        return ObsMarkerCodec.encodeV1(new ObsMarker(pre, List.of(succ), 0, 2.0, 0, null, meta));
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .limits(HgLimits.builder().maxSuccessorResults(20_000).maxSuccessorVisits(5_000_000).build()).build();
        List<NodeId> nodes = new java.util.ArrayList<>();
        try (Hg hg = Hg.init().setDirectory(dir).setOptions(OpenOptions.defaults().environment(env)).call()) {
            NodeId prevNode = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@x>")).setMessage("a").setAllowEmpty(true).call().node();
            nodes.add(prevNode);
            for (int i = 1; i <= 10_000; i++) {
                prevNode = hg.commit().setParent(new ParentSpec.Node(prevNode)).setUser(new HgUser("t <t@x>")).setMessage("c" + i)
                        .setAllowEmpty(true).call().node();
                nodes.add(prevNode);
            }
        }
        Path store = dir.resolve(".hg/store/obsstore");
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(store))) {
            o.write(1);
            // chain: c0 -> c1 -> ... -> c10000 (all revisions present in the repository)
            for (int i = 0; i < 10_000; i++) {
                o.write(enc(nodes.get(i).toBytes(), nodes.get(i + 1).toBytes()));
            }
            // the remaining 190,000 markers are unrelated to each other
            for (long i = 0; i < 190_000; i++) {
                o.write(enc(node(1_000_000 + 2 * i), node(1_000_000 + 2 * i + 1)));
            }
        }
        try (Hg hg = Hg.open(dir, OpenOptions.defaults().environment(env).scope(io.github.search5.hg4j.HgScope.INCLUDING_SECRET_AND_HIDDEN))) {
            var s = hg.successors().setRevision(new Rev(0)).call();
            var p = hg.predecessors().setRevision(new Rev(0)).call();
            if (s.all().size() != 10_000 || s.markers().size() != 1 || !p.all().isEmpty()) {
                System.out.println("BAD " + s.all().size() + " " + s.markers().size() + " " + p.all().size());
                System.exit(2);
            }
            System.out.println("OK all=" + s.all().size() + " maxMemory=" + Runtime.getRuntime().maxMemory());
        }
    }
}
