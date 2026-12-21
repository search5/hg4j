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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.ObsMarker;
import io.github.search5.hg4j.internal.query.ObsStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U3, U6: the definition of relevant markers matches the recorded expectations (RT-14: D-1 to D-23 of
 * {@code observed-relevant-pull.txt}; RT-15: chains that cross a secret changeset, with the rules of {@code observed-secret-leak.txt};
 * RT-16: part payload of 73 bytes for version 1 and 84 bytes for version 0, while the recorded expectation says 85). Each scene's
 * repository is built with real hg, and the marker list the receiving side ends up with is taken from the {@code obsmarkers}
 * part of the server's {@code getbundle} (the receiver is an empty repository holding only R).
 */
class ObsRelevantVectorTest {
    private static final String Z = "0".repeat(40);
    private static final HexFormat HEX = HexFormat.of();

    /** A scene: revision name maps to parent name (null means a child of R), markers, names to pull (an empty list means all), and whether to publish. */
    private record Scene(String id, Map<String, String> nodes, List<String[]> markers, List<String> pull, boolean publish) {}

    static Map<String, String> nodes(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static List<String[]> ml(String[]... a) {
        return List.of(a);
    }

    private static String[] mk(String pre, String... succ) {
        String[] a = new String[succ.length + 1];
        a[0] = pre;
        System.arraycopy(succ, 0, a, 1, succ.length);
        return a;
    }

    private static List<Scene> scenes() {
        List<Scene> s = new ArrayList<>();
        s.add(new Scene("M1", nodes("x", null, "y", null), ml(mk("x", "y")), List.of("y"), false));
        s.add(new Scene("M2", nodes("x", null, "y", null, "c", "x"), ml(mk("x", "y")), List.of("c"), false));
        s.add(new Scene("M3", nodes("x", null, "y", null, "z", null), ml(mk("x", "y"), mk("y", "z")), List.of("z"), false));
        s.add(new Scene("M5", nodes("p", null, "q", null, "w", null), ml(mk("p", "q")), List.of("w"), false));
        s.add(new Scene("M6", nodes("x", null, "c", "x"), ml(mk("x", "1".repeat(40))), List.of("c"), false));
        s.add(new Scene("M7", nodes("x", null, "c", "x"), ml(mk("x")), List.of("c"), false));
        s.add(new Scene("M8", nodes("x", null, "y", null, "z", null, "cy", "y"), ml(mk("x", "y"), mk("y", "z")), List.of("cy"), false));
        s.add(new Scene("M9", nodes("x", null, "a", null, "b", null), ml(mk("x", "a", "b")), List.of("a"), false));
        s.add(new Scene("M10", nodes("a", null, "ca", "a", "x", null, "y", null), ml(mk("a", "x"), mk("x", "y")), List.of("ca"), false));
        s.add(new Scene("M11", nodes("s", null, "t", null), ml(mk("s", "t")), List.of("t"), false));
        s.add(new Scene("M12", nodes("x", null, "y", null, "z", null), ml(mk("x", "y"), mk("x", "z")), List.of("y"), false));
        s.add(new Scene("M13", nodes("x", null, "c", "x", "y", null), ml(mk("y", "x")), List.of("c"), false));
        s.add(new Scene("M14", nodes("x", null, "a", null, "b", null, "c", null), ml(mk("x", "a", "b"), mk("b", "c")), List.of("a"), false));
        s.add(new Scene("M15", nodes("z", null), ml(mk("z")), List.of("z"), false));
        s.add(new Scene("M16", nodes("y", null), ml(mk("2".repeat(40), "y")), List.of("y"), false));
        s.add(new Scene("M17", nodes("x", null, "y", null, "c", "x"), ml(mk("x", "y")), List.of("c"), true));
        s.add(new Scene("M18", nodes("m", null, "y", null), ml(mk("m", "y")), List.of("y"), true));
        s.add(new Scene("M19", nodes("x", null, "y", null, "z", null, "cy", "y"), ml(mk("x", "y"), mk("y", "z")), List.of("cy", "z"), false));
        s.add(new Scene("M20", nodes("z", null, "x", null, "y", null, "a", null), ml(mk("z", "x"), mk("x", "y"), mk("y", "a")), List.of("a"), false));
        s.add(new Scene("M21", nodes("x", null, "c", "x"), ml(mk("x", "3".repeat(40))), List.of(), false));
        s.add(new Scene("M23", nodes("c", null, "e", "c"), ml(mk("c")), List.of("e"), false));
        return s;
    }

    /** Scene id mapped to the list of dst markers, read from the expectation file. */
    private static Map<String, List<String>> expected() throws IOException {
        Path file = vectors.Vectors.dir().resolve("S17/observed-relevant-pull.txt");
        assumeTrue(Files.exists(file), "정답 파일 없음");
        Map<String, List<String>> out = new TreeMap<>();
        String id = null;
        for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            Matcher h = Pattern.compile("^## (M\\d+) ").matcher(l);
            if (h.find()) {
                id = h.group(1);
            } else if (id != null && l.startsWith("  dst markers:")) {
                List<String> v = new ArrayList<>();
                Matcher m = Pattern.compile("'([^']*)'").matcher(l);
                while (m.find()) {
                    v.add(m.group(1));
                }
                out.put(id, v);
            }
        }
        return out;
    }

    /** Scene {@code D-23} has only a description line in the expectation file, so it is written out here: the receiver gets {@code c->()}. */
    private static List<String> want(Map<String, List<String>> exp, String id) {
        return id.equals("M23") ? List.of("c->()") : exp.get(id);
    }

    static String hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o.out().strip();
    }

    static Map<String, String> build(Path repo, Map<String, String> nodes, boolean publish) throws Exception {
        Files.createDirectories(repo);
        hg(repo, "init");
        Files.writeString(repo.resolve(".hg/hgrc"), "[phases]\npublish=" + publish + "\n");
        Map<String, String> names = new LinkedHashMap<>();
        String[] cur = {null};
        long[] t = {0};
        java.util.function.BiConsumer<String, String> commit = (name, parent) -> {
            try {
                if (cur[0] != null && !cur[0].equals(parent)) {
                    hg(repo, "update", "-q", "-r", names.get(parent));
                }
                Files.writeString(repo.resolve("f_" + name), name);
                hg(repo, "commit", "-q", "-A", "-m", name, "-u", "t", "-d", t[0]++ + " 0");
                names.put(name, hg(repo, "log", "-r", ".", "-T", "{node}"));
                cur[0] = name;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        commit.accept("R", null);
        for (Map.Entry<String, String> e : nodes.entrySet()) {
            commit.accept(e.getKey(), e.getValue() == null ? "R" : e.getValue());
        }
        return names;
    }

    private static String nameOf(Map<String, String> names, byte[] node) {
        String hex = HEX.formatHex(node);
        for (Map.Entry<String, String> e : names.entrySet()) {
            if (e.getValue().equals(hex)) {
                return e.getKey();
            }
        }
        return "<" + hex.substring(0, 4) + ">";
    }

    private static String render(Map<String, String> names, ObsMarker m) {
        List<String> s = new ArrayList<>();
        for (byte[] n : m.successors()) {
            s.add(nameOf(names, n));
        }
        return nameOf(names, m.precursor()) + "->" + (s.isEmpty() ? "()" : String.join(",", s));
    }

    /** Version and record texts of the {@code obsmarkers} part that getbundle produced; version is -1 when there is no part. */
    record Out(int version, List<String> markers, int payloadSize) {}

    static Out getbundle(WireFixture f, Map<String, String> names, String obsCaps, String heads) throws Exception {
        String caps = "HG20,bundle2=" + java.net.URLEncoder.encode("HG20\nchangegroup=01,02\nlistkeys\nphases=heads\nobsmarkers=" + obsCaps,
                StandardCharsets.UTF_8);
        WireReplay.Got g = f.http("getbundle", "bundlecaps", caps, "common", Z, "heads", heads, "obsmarkers", "1", "cg", "1", "listkeys",
                "phases", "phases", "1");
        try (BundleReader r = BundleReader.open(new ByteArrayInputStream(g.data()), ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                byte[] b = p.payloadBytes();
                if (p.kind().equals("obsmarkers")) {
                    List<String> out = new ArrayList<>();
                    int[] ver = {-1};
                    ObsStore.readPart(new ByteArrayInputStream(b), m -> out.add(render(names, m)));
                    return new Out(b[0], out.stream().sorted().toList(), b.length);
                }
            }
        }
        return new Out(-1, List.of(), 0);
    }

    @Test
    void theRelevantMarkersMatchTheObservedPulls() throws Exception { // RT-14
        assumeTrue(TestHg.available(), "hg 없음");
        Map<String, List<String>> exp = expected();
        List<String> bad = new ArrayList<>();
        for (Scene sc : scenes()) {
            Path work = SafeFiles.newTempDir("s17rel-");
            try {
                Map<String, String> names = build(work.resolve("src"), sc.nodes(), sc.publish());
                for (String[] m : sc.markers()) {
                    String pre = names.getOrDefault(m[0], m[0]);
                    List<String> a = new ArrayList<>(List.of("--config", "experimental.evolution=all", "debugobsolete", pre));
                    for (int i = 1; i < m.length; i++) {
                        a.add(names.getOrDefault(m[i], m[i]));
                    }
                    hg(work.resolve("src"), a.toArray(new String[0]));
                }
                try (WireFixture f = WireFixture.over(work, work.resolve("src"), "")) {
                    f.options.push.evolutionExchange = true;
                    String heads;
                    if (sc.pull().isEmpty()) {
                        heads = f.text(f.http("heads")).strip();
                    } else {
                        List<String> hs = new ArrayList<>();
                        for (String n : sc.pull()) {
                            hs.add(names.get(n));
                        }
                        heads = String.join(" ", hs);
                    }
                    Out got = getbundle(f, names, "V1", heads);
                    if (!got.markers().equals(want(exp, sc.id()))) {
                        bad.add(sc.id() + " 정답 " + want(exp, sc.id()) + " 실제 " + got.markers());
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        assertThat(bad).isEmpty();
    }

    private Path work;

    private WireFixture fixture(Map<String, String> nodes, List<String[]> markers, Map<String, String>[] namesOut) throws Exception {
        work = SafeFiles.newTempDir("s17rel-");
        Map<String, String> names = build(work.resolve("src"), nodes, false);
        for (String[] m : markers) {
            List<String> a = new ArrayList<>(List.of("--config", "experimental.evolution=all", "debugobsolete", "-u", "t <t@x>", "-d", "1000000000 -32400", names.getOrDefault(m[0], m[0])));
            for (int i = 1; i < m.length; i++) {
                a.add(names.getOrDefault(m[i], m[i]));
            }
            hg(work.resolve("src"), a.toArray(new String[0]));
        }
        namesOut[0] = names;
        WireFixture f = WireFixture.over(work, work.resolve("src"), "");
        f.options.push.evolutionExchange = true;
        return f;
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void theMarkerPartIs73BytesInVersionOneAnd84InVersionZero() throws Exception { // RT-16
        assumeTrue(TestHg.available(), "hg 없음");
        Map<String, String>[] nm = new Map[1];
        try (WireFixture f = fixture(nodes("x", null, "y", null), ml(mk("x", "y")), nm)) {
            // the vector has 73 (version 1) and 85 (version 0) bytes for its own record; this record has the same version-1 size and a
            // version-0 metadata text that is one byte shorter (the date text), so version 0 is 84 here
            assertThat(getbundle(f, nm[0], "V0,V1", nm[0].get("y")).payloadSize()).isEqualTo(73);
            assertThat(getbundle(f, nm[0], "V1", nm[0].get("y")).payloadSize()).isEqualTo(73);
            assertThat(getbundle(f, nm[0], "V0", nm[0].get("y")).payloadSize()).isEqualTo(84);
            assertThat(getbundle(f, nm[0], "V1,V0", nm[0].get("y")).version()).isEqualTo(1);
            assertThat(getbundle(f, nm[0], "V0,V1,V2", nm[0].get("y")).version()).isEqualTo(1);
            assertThat(getbundle(f, nm[0], "V2", nm[0].get("y")).version()).isEqualTo(-1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aChainThroughASecretChangesetIsNotSent() throws Exception { // RT-15
        assumeTrue(TestHg.available(), "hg 없음");
        Map<String, String>[] nm = new Map[1];
        try (WireFixture f = fixture(nodes("w", null, "x", null, "cx", "x", "s", null, "y", null),
                ml(mk("w", "x"), mk("x", "s"), mk("s", "y")), nm)) {
            hg(work.resolve("src"), "--hidden", "phase", "--secret", "--force", "-r", nm[0].get("s"));
            f.reopen();
            // y alone: all three markers touch the chain, none goes out (the chain is filtered first and then closed)
            assertThat(getbundle(f, nm[0], "V1", nm[0].get("y")).markers()).isEmpty();
            // the child of x pulled: only w->x
            assertThat(getbundle(f, nm[0], "V1", nm[0].get("cx")).markers()).containsExactly("w->x");
            // listkeys obsolete names no marker with the secret changeset either
            String keys = f.text(f.http("listkeys", "namespace", "obsolete"));
            // a single record (w->x, 53 bytes in version 0) is dumped; the two records that touch the secret changeset are not
            assertThat(keys.strip().lines().count()).isEqualTo(1);
            assertThat(keys).startsWith("dump0\t");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void listkeysPhasesIsTheSameWithTheSwitchOnAndOff() throws Exception { // RT-60
        assumeTrue(TestHg.available(), "hg 없음");
        Map<String, String>[] nm = new Map[1];
        try (WireFixture f = fixture(nodes("x", null, "y", null, "c", "y"), ml(mk("x", "y")), nm)) {
            f.options.push.evolutionExchange = false;
            String off = f.text(f.http("listkeys", "namespace", "phases"));
            f.options.push.evolutionExchange = true;
            String on = f.text(f.http("listkeys", "namespace", "phases"));
            assertThat(on).isEqualTo(off);
            for (String cmd : new String[] {"heads", "branchmap"}) {
                f.options.push.evolutionExchange = false;
                String a = f.text(f.http(cmd));
                f.options.push.evolutionExchange = true;
                assertThat(f.text(f.http(cmd))).as(cmd).isEqualTo(a); // RT-53
            }
            f.options.push.evolutionExchange = false;
            String known = f.text(f.http("known", "nodes", nm[0].get("x") + " " + nm[0].get("y")));
            f.options.push.evolutionExchange = true;
            assertThat(f.text(f.http("known", "nodes", nm[0].get("x") + " " + nm[0].get("y")))).isEqualTo(known);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
