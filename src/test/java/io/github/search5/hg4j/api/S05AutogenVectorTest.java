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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** The recorded S05 10a clone bundle autogeneration vectors (vectors/S05/autogen.json.xz, scene 15, step 40): replays settings, commits and checks. */
@Order(5)
@Tag("slow") // a class whose recording replay takes minutes: slowTest collects such classes and runs them in parallel (BUILD.md)
class S05AutogenVectorTest {
    private static final String HEAD = "[extensions]\nclonebundles=\n[clone-bundles]\n";

    private static Map<String, Object> state(Path work, Path repo, boolean err) throws Exception {
        Path manifest = repo.resolve(".hg/clonebundles.manifest");
        Path cache = repo.resolve(".hg/bundle-cache");
        List<Object> man = new ArrayList<>();
        if (Files.exists(manifest)) {
            for (String line : Files.readString(manifest, StandardCharsets.ISO_8859_1).split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                String[] w = line.split("\\s+");
                String spec = null;
                for (String a : Arrays.asList(w).subList(1, w.length)) {
                    if (a.startsWith("BUNDLESPEC=")) {
                        spec = a.substring(11);
                    }
                }
                Map<String, Object> m = new TreeMap<>();
                m.put("spec", spec);
                List<String> nodes = null;
                if (w[0].startsWith("peer-bundle-cache://")) {
                    S08VectorTest.Run r = S08VectorTest.hg(work, List.of("debugbundle", "--part-type", "changegroup",
                            cache.resolve(w[0].substring("peer-bundle-cache://".length())).toString()));
                    nodes = new ArrayList<>(Arrays.stream(r.out().split("\n")).filter(l -> l.startsWith("    "))
                            .map(String::strip).sorted().toList());
                }
                m.put("nodes", nodes);
                man.add(m);
            }
        }
        man.sort((a, b) -> String.valueOf(((Map<?, ?>) a).get("spec")).compareTo(String.valueOf(((Map<?, ?>) b).get("spec"))));
        long files = 0;
        if (Files.isDirectory(cache)) {
            try (var s = Files.list(cache)) {
                files = s.count();
            }
        }
        Map<String, Object> out = new TreeMap<>();
        out.put("manifest", man);
        out.put("files", files);
        out.put("err", err);
        return out;
    }

    @Test
    void autogenerationMatchesTheVectors() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        List<Object> scenarios = Json.list(Vectors.json("S05", "autogen.json.xz"));
        List<String> failures = new ArrayList<>();
        int steps = 0;
        int ok = 0;
        for (Object o : scenarios) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            Path work = SafeFiles.newTempDir("s05ag-");
            try {
                Path repo = work.resolve(name);
                assertThat(S08VectorTest.hg(work, List.of("init", repo.toString())).rc()).isZero();
                int k = 0;
                int i = 0;
                for (Object oo : Json.list(sc.get("ops"))) {
                    Map<String, Object> op = Json.map(oo);
                    switch (Json.str(op.get("op"))) {
                        case "hgrc" -> Files.writeString(repo.resolve(".hg/hgrc"), HEAD + Json.str(op.get("text")));
                        case "commit" -> {
                            for (int c = 0; c < Json.num(op.get("n")); c++) {
                                k++;
                                boolean sec = "secret".equals(op.get("phase"));
                                String par = S08VectorTest.hg(work, List.of("-R", repo.toString(), "log", "-r", ".", "-T",
                                        "{node}")).out();
                                Files.writeString(repo.resolve(sec ? "s" : "f"), k + "\n", java.nio.file.StandardOpenOption.CREATE,
                                        java.nio.file.StandardOpenOption.APPEND);
                                List<String> a = new ArrayList<>(List.of("-R", repo.toString(), "commit", "-Aqm", "c" + k, "-u",
                                        "t", "-d", "0 0"));
                                if (sec) {
                                    a.addAll(List.of("--config", "phases.new-commit=secret"));
                                }
                                assertThat(S08VectorTest.hg(work, a).rc()).isZero();
                                if (sec) {
                                    S08VectorTest.hg(work, List.of("-R", repo.toString(), "update", "-q", "-r",
                                            par.replace("0", "").isEmpty() ? "null" : par));
                                }
                            }
                        }
                        case "refresh" -> {
                            boolean err = false;
                            try (Hg h = Hg.open(repo)) {
                                h.cloneBundles().call();
                            } catch (HgException e) {
                                err = true;
                            }
                            Map<String, Object> got = state(work, repo, err);
                            Map<String, Object> want = Json.map(Json.map(Json.list(sc.get("steps")).get(i)).get("want"));
                            steps++;
                            i++;
                            if (normalize(got).equals(normalize(want))) {
                                ok++;
                            } else {
                                failures.add(name + " 단계 " + i + " 후보 " + got.toString().substring(0, Math.min(300, got.toString().length()))
                                        + " 정답 " + want.toString().substring(0, Math.min(300, want.toString().length())));
                            }
                        }
                        default -> throw new IllegalStateException(op.toString());
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S05 autogen: " + ok + " / " + steps);
        failures.forEach(f -> System.out.println("  FAIL " + f));
        assertThat(steps).isEqualTo(40);
        assertThat(failures).isEmpty();
    }

    private static String normalize(Object o) {
        if (o instanceof Map<?, ?> m) {
            TreeMap<String, String> t = new TreeMap<>();
            m.forEach((k, v) -> t.put(String.valueOf(k), normalize(v)));
            return t.toString();
        }
        if (o instanceof List<?> l) {
            return l.stream().map(S05AutogenVectorTest::normalize).toList().toString();
        }
        if (o instanceof Number n) {
            return String.valueOf(n.longValue());
        }
        return String.valueOf(o);
    }
}
