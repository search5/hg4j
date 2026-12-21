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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidates R3b2-10 and R3b2-11 (S08 R-59 and others): the remote (a fake server) answers getbundle with an abnormal bundle2 response. A {@link TamperProxy} in front of a real hg server
 * splits the genuine response into parts ({@link Bundle2Edit}) and duplicates parts, reorders them, or changes part parameters (nbchanges,
 * version, targetphase, and so on) and the phase-heads content. The same tampering is served to a real hg 7.2 client and to this library's pull, and the outcome (success or failure), the received revisions,
 * their phases, and verify are compared. Cases where this library is stricter than hg are listed with the reason in {@link #STRICTER}.
 */
class Bundle2ResponseShapesHgTest {
    private static Path work;
    private static Path src;

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("b2shape-");
        src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        Files.writeString(src.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
        for (int i = 1; i <= 4; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Obs(boolean ok, String revs, int verifyRc) {}

    private static Path partialClone(String name) throws Exception {
        Path dst = work.resolve("dst-" + name);
        // A name starting with up- uses a repository that already has everything (a pull with nothing new), otherwise a repository that has only the first two revisions
        List<String> a = new ArrayList<>(List.of("clone", "-q"));
        if (!name.substring(2).startsWith("up-")) {
            a.addAll(List.of("-r", "1"));
        }
        a.addAll(List.of(src.toString(), dst.toString()));
        assertThat(TestHg.run(work, a.toArray(String[]::new)).rc()).isZero();
        return dst;
    }

    private static Obs observe(Path dst, boolean ok) throws Exception {
        String revs = TestHg.run(dst, "log", "-T", "{rev}:{phase} ").out().trim();
        return new Obs(ok, revs, TestHg.run(work, "-R", dst.toString(), "verify", "-q").rc());
    }

    private static Obs hgClient(String name, int port) throws Exception {
        Path dst = partialClone("h-" + name);
        int rc = TestHg.run(work, "-R", dst.toString(), "pull", "-q", "http://127.0.0.1:" + port + "/").rc();
        return observe(dst, rc == 0);
    }

    private static Obs ours(String name, int port) throws Exception {
        Path dst = partialClone("o-" + name);
        HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
        boolean ok = true;
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            h.pull().setSource("http://127.0.0.1:" + port + "/").call();
        } catch (Throwable t) {
            ok = false;
        }
        return observe(dst, ok);
    }

    private static Bundle2Edit.P find(Bundle2Edit.Stream s, String type) {
        for (Bundle2Edit.P p : s.parts()) {
            if (p.type.equalsIgnoreCase(type)) {
                return p;
            }
        }
        throw new IllegalStateException(type + " 파트가 없다: " + s.parts());
    }

    private static UnaryOperator<byte[]> edit(java.util.function.Consumer<Bundle2Edit.Stream> f) {
        return b -> {
            Bundle2Edit.Stream s = Bundle2Edit.parse(b);
            Bundle2Edit.Stream t = new Bundle2Edit.Stream(s.params(), new ArrayList<>(s.parts()));
            f.accept(t);
            return Bundle2Edit.write(t);
        };
    }

    private static byte[] rec(int phase, byte[] node) {
        return ByteBuffer.allocate(4 + node.length).putInt(phase).put(node).array();
    }

    private static byte[] node(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static Map<String, UnaryOperator<byte[]>> cases() {
        Map<String, UnaryOperator<byte[]>> m = new LinkedHashMap<>();
        m.put("ok", edit(s -> { }));
        // R3b2-10: duplicated and reordered parts
        m.put("changegroup-twice", edit(s -> {
            Bundle2Edit.P c = find(s, "CHANGEGROUP").copy();
            c.id = 9;
            s.parts().add(c);
        }));
        m.put("changegroup-twice-same-id", edit(s -> s.parts().add(find(s, "CHANGEGROUP").copy())));
        m.put("phase-heads-twice", edit(s -> {
            Bundle2Edit.P c = find(s, "PHASE-HEADS").copy();
            c.id = 9;
            s.parts().add(c);
        }));
        m.put("phase-heads-first", edit(s -> {
            Bundle2Edit.P c = find(s, "PHASE-HEADS");
            s.parts().remove(c);
            s.parts().add(0, c);
        }));
        m.put("changegroup-last", edit(s -> {
            Bundle2Edit.P c = find(s, "CHANGEGROUP");
            s.parts().remove(c);
            s.parts().add(c);
        }));
        m.put("changegroup-missing", edit(s -> s.parts().remove(find(s, "CHANGEGROUP"))));
        m.put("phase-heads-missing", edit(s -> s.parts().remove(find(s, "PHASE-HEADS"))));
        m.put("listkeys-missing", edit(s -> s.parts().remove(find(s, "LISTKEYS"))));
        m.put("unknown-mandatory-part", edit(s -> {
            Bundle2Edit.P c = new Bundle2Edit.P();
            c.type = "WEIRDPART";
            c.id = 9;
            c.payload = new byte[0];
            s.parts().add(c);
        }));
        m.put("unknown-advisory-part", edit(s -> {
            Bundle2Edit.P c = new Bundle2Edit.P();
            c.type = "weirdpart";
            c.id = 9;
            c.payload = new byte[] {1, 2, 3};
            s.parts().add(c);
        }));
        // R3b2-10: part parameters
        for (String n : new String[] {"0", "1", "3", "99", "-1", "x", "", "9999999999999999999", "+1", "01", "1_0", " 1", "1 ", "0x1", "1.0", "1e2", "-0", "1__0", "_1"}) {
            m.put("nbchanges-" + (n.isEmpty() ? "empty" : n), edit(s -> find(s, "CHANGEGROUP").set("nbchanges", n)));
        }
        m.put("nbchanges-missing", edit(s -> find(s, "CHANGEGROUP").adv.removeIf(a -> a[0].equals("nbchanges"))));
        for (String n : new String[] {"01", "02", "04", "", "x", "3"}) {
            m.put("version-" + (n.isEmpty() ? "empty" : n), edit(s -> find(s, "CHANGEGROUP").set("version", n)));
        }
        for (String n : new String[] {"0", "1", "2", "3", "-1", "x", "", "-2", "-3", "-4", "4", "+1", "01", "1_0", " 1", "1 ", "99999999999", "1.0"}) {
            m.put("targetphase-" + (n.isEmpty() ? "empty" : n), edit(s -> find(s, "CHANGEGROUP").set("targetphase", n)));
        }
        // R3b2-11: phase-heads content
        String unknown = "ee".repeat(20);
        m.put("ph-unknown-node", edit(s -> find(s, "PHASE-HEADS").payload = rec(1, node(unknown))));
        m.put("ph-unknown-node-public", edit(s -> find(s, "PHASE-HEADS").payload = rec(0, node(unknown))));
        for (int ph : new int[] {0, 2, 3, 4, 5, 255, -1, Integer.MAX_VALUE}) {
            m.put("ph-phase-" + ph, edit(s -> {
                byte[] old = find(s, "PHASE-HEADS").payload;
                find(s, "PHASE-HEADS").payload = rec(ph, java.util.Arrays.copyOfRange(old, 4, 24));
            }));
        }
        m.put("ph-empty", edit(s -> find(s, "PHASE-HEADS").payload = new byte[0]));
        m.put("ph-truncated-23", edit(s -> find(s, "PHASE-HEADS").payload = java.util.Arrays.copyOf(find(s, "PHASE-HEADS").payload, 23)));
        m.put("ph-trailing-3", edit(s -> {
            byte[] old = find(s, "PHASE-HEADS").payload;
            byte[] n = java.util.Arrays.copyOf(old, old.length + 3);
            find(s, "PHASE-HEADS").payload = n;
        }));
        m.put("ph-duplicated-record", edit(s -> {
            byte[] old = find(s, "PHASE-HEADS").payload;
            byte[] n = new byte[old.length * 2];
            System.arraycopy(old, 0, n, 0, old.length);
            System.arraycopy(old, 0, n, old.length, old.length);
            find(s, "PHASE-HEADS").payload = n;
        }));
        m.put("ph-conflicting-records", edit(s -> {
            byte[] old = find(s, "PHASE-HEADS").payload;
            byte[] other = rec(0, java.util.Arrays.copyOfRange(old, 4, 24));
            byte[] n = new byte[old.length * 2];
            System.arraycopy(old, 0, n, 0, old.length);
            System.arraycopy(other, 0, n, old.length, old.length);
            find(s, "PHASE-HEADS").payload = n;
        }));
        m.put("ph-null-node", edit(s -> find(s, "PHASE-HEADS").payload = rec(1, new byte[20])));
        m.put("listkeys-only", edit(s -> {
            s.parts().remove(find(s, "CHANGEGROUP"));
            s.parts().remove(find(s, "PHASE-HEADS"));
        }));
        m.put("phase-heads-only", edit(s -> {
            s.parts().remove(find(s, "CHANGEGROUP"));
            s.parts().remove(find(s, "LISTKEYS"));
        }));
        m.put("changegroup-only", edit(s -> {
            s.parts().remove(find(s, "PHASE-HEADS"));
            s.parts().remove(find(s, "LISTKEYS"));
        }));
        m.put("listkeys-before-changegroup", edit(s -> {
            Bundle2Edit.P c = find(s, "LISTKEYS");
            s.parts().remove(c);
            s.parts().add(0, c);
        }));
        m.put("up-ok", edit(s -> { }));
        m.put("up-ph-public", edit(s -> find(s, "PHASE-HEADS").payload = rec(0, java.util.Arrays.copyOfRange(find(s, "PHASE-HEADS").payload, 4, 24))));
        m.put("up-ph-unknown", edit(s -> find(s, "PHASE-HEADS").payload = rec(0, node("ee".repeat(20)))));
        m.put("up-ph-secret", edit(s -> find(s, "PHASE-HEADS").payload = rec(2, java.util.Arrays.copyOfRange(find(s, "PHASE-HEADS").payload, 4, 24))));
        m.put("up-ph-phase-3", edit(s -> find(s, "PHASE-HEADS").payload = rec(3, java.util.Arrays.copyOfRange(find(s, "PHASE-HEADS").payload, 4, 24))));
        m.put("up-ph-missing", edit(s -> s.parts().remove(find(s, "PHASE-HEADS"))));
        m.put("up-extra-changegroup", edit(s -> {
            Bundle2Edit.P c = new Bundle2Edit.P();
            c.type = "CHANGEGROUP";
            c.id = 9;
            c.mand.add(new String[] {"version", "02"});
            c.payload = new byte[12];
            s.parts().add(0, c);
        }));
        m.put("ph-with-param", edit(s -> find(s, "PHASE-HEADS").set("extra", "1")));
        return m;
    }

    private static final Map<String, String> STRICTER = Map.of();

    @Test
    void oddGetbundleResponsesAreHandledLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, UnaryOperator<byte[]>> e : cases().entrySet()) {
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of("phases.publish=false"));
                    TamperProxy proxy = new TamperProxy(serve.port, Set.of(), Map.of(), "", 0).transform("getbundle", e.getValue())) {
                Obs h = hgClient(e.getKey(), proxy.port);
                Obs o = ours(e.getKey(), proxy.port);
                System.err.println(e.getKey() + " hg=" + h + " ours=" + o);
                if (!h.equals(o) && !STRICTER.containsKey(e.getKey())) {
                    diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
        }
        assertThat(diffs.toString()).isEmpty();
    }
}
