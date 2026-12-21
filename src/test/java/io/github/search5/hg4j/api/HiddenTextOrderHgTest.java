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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S10 B-67f, B-67k: the order hg keeps when marker combinations have the same set of elements and differ only in order. Intermediate nodes
 * use hex texts (P, Q) that do not exist in the repository to fix the order of the successor list. The texts are compared with real hg.
 */
@Tag("serial")
class HiddenTextOrderHgTest {
    private static final String P = "1".repeat(40);
    private static final String Q = "e".repeat(40);

    private static String hg(Path dir, String... args) throws Exception {
        List<String> full = new ArrayList<>(List.of("--config", "experimental.evolution.createmarkers=true"));
        full.addAll(List.of(args));
        TestHg.Out o = TestHg.run(dir, full.toArray(String[]::new));
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private record Scene(String name, String[]... markers) {}

    private static String[] m(String... words) {
        return words;
    }

    private static void copy(Path from, Path to) throws Exception {
        try (var walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Files.copy(p, to.resolve(from.relativize(p).toString()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    @Test
    void 같은_marker_안의_순서만_다른_조합이_hg_와_같다(@TempDir Path work) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path base = Files.createDirectory(work.resolve("base"));
        hg(base, "init", ".");
        Map<String, String> node = new LinkedHashMap<>(Map.of("P", P, "Q", Q));
        for (String name : new String[] {"root", "x", "a", "b", "c", "d"}) {
            if (!name.equals("root")) {
                hg(base, "update", "-q", "-C", "-r", "0");
            }
            Files.writeString(base.resolve(name), name + "\n");
            hg(base, "commit", "-A", "-m", name, "-u", "t", "-d", "0 0");
            node.put(name, hg(base, "log", "-r", "tip", "-T", "{node}"));
        }
        hg(base, "update", "-q", "-r", "0");
        for (String fake : new String[] {"u", "v", "w"}) {
            node.put(fake, String.format("%02x", (int) fake.charAt(0)).repeat(20));
        }
        List<Scene> scenes = new ArrayList<>();
        for (String[] pair : new String[][] {{"a", "b"}, {"b", "a"}, {"c", "d"}, {"d", "c"}}) {
            scenes.add(new Scene("중간 node " + pair[0] + pair[1], m("x", "u", "v"), m("u", "P"), m("u", "Q"), m("P", pair[0]), m("Q", pair[1]),
                    m("v", pair[0]), m("v", pair[1])));
            scenes.add(new Scene("곧바로 " + pair[0] + pair[1], m("x", "u", "v"), m("u", pair[0]), m("u", pair[1]), m("v", pair[1]), m("v", pair[0])));
        }
        scenes.add(new Scene("셋", m("x", "u", "c", "w"), m("u", "a"), m("u", "b"), m("w", "a"), m("w", "b")));
        scenes.add(new Scene("뒤 successor", m("x", "u", "v", "w"), m("u"), m("v", "P"), m("v", "Q"), m("P", "c", "d", "a"), m("Q", "d", "c", "b"),
                m("w", "a", "b")));
        scenes.add(new Scene("뒤 successor 반대", m("x", "u", "v", "w"), m("u"), m("v", "P"), m("v", "Q"), m("P", "d", "c", "b"),
                m("Q", "c", "d", "a"), m("w", "a", "b")));
        scenes.add(new Scene("두 marker 사이", m("x", "a", "b"), m("x", "b", "a")));
        scenes.add(new Scene("겹침 0", m("x", "w", "c"), m("w", "u", "v"), m("u", "a"), m("u", "b"), m("v", "b"), m("v", "a")));
        scenes.add(new Scene("겹침 두 갈래 0", m("x", "w", "c"), m("w", "u", "v"), m("w", "b", "a", "d"), m("u", "a"), m("u", "b"),
                m("v", "b"), m("v", "a")));
        scenes.add(new Scene("겹침 1", m("x", "w", "c"), m("w", "u", "v"), m("u", "b"), m("u", "a"), m("v", "a"), m("v", "b")));
        scenes.add(new Scene("겹침 두 갈래 1", m("x", "w", "c"), m("w", "u", "v"), m("w", "a", "b", "d"), m("u", "b"), m("u", "a"),
                m("v", "a"), m("v", "b")));
        scenes.add(new Scene("겹침 2", m("x", "c", "w"), m("w", "u", "v"), m("u", "a"), m("u", "b"), m("v", "b"), m("v", "a")));
        scenes.add(new Scene("겹침 두 갈래 2", m("x", "c", "w"), m("w", "u", "v"), m("w", "b", "a", "d"), m("u", "a"), m("u", "b"),
                m("v", "b"), m("v", "a")));
        scenes.add(new Scene("겹침 3", m("x", "c", "w"), m("w", "u", "v"), m("u", "b"), m("u", "a"), m("v", "a"), m("v", "b")));
        scenes.add(new Scene("겹침 두 갈래 3", m("x", "c", "w"), m("w", "u", "v"), m("w", "a", "b", "d"), m("u", "b"), m("u", "a"),
                m("v", "a"), m("v", "b")));
        List<String> diffs = new ArrayList<>();
        int i = 0;
        for (Scene s : scenes) {
            Path dir = work.resolve("s" + i++);
            copy(base, dir); // a clone would make the revisions public, so they would not be hidden
            for (String[] marker : s.markers()) {
                List<String> args = new ArrayList<>(List.of("debugobsolete"));
                for (String word : marker) {
                    args.add(node.get(word));
                }
                hg(dir, args.toArray(String[]::new));
            }
            List<String> bins = new ArrayList<>(List.of("/usr/bin/hg"));
            if (TestHg.rustAvailable()) {
                bins.add(TestHg.RUST); // compare reads only
            }
            List<String> wants = new ArrayList<>();
            for (String bin : bins) {
                TestHg.Out o = TestHg.runWith(bin, dir, "--config", "experimental.evolution=all", "log", "-r", node.get("x"));
                wants.add(o.out());
            }
            String got;
            try (Hg h = Hg.open(dir, OpenOptions.defaults())) {
                got = "";
                h.resolve().setName(node.get("x")).call();
            } catch (HgException e) {
                got = e.getMessage();
            }
            for (String want : wants) {
                if (!want.contains("abort: " + got)) {
                    diffs.add(s.name() + "\n  hg: " + want + "\n  우리: " + got);
                }
            }
        }
        assertThat(diffs).isEmpty();
    }
}
