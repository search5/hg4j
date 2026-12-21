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

import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Part order of the getbundle response (C-1 and V08 of S04 5.2). For each {@code getbundle} step of the recorded scenes, compares the order
 * of part kinds real hg sent with the order this server sends (the existing replay sorts parts before comparing, so it does not see order).
 * Responses with an unknown compression or framing that cannot be read are skipped.
 */
class WirePartOrderTest {
    private static List<String> kinds(byte[] bundle) {
        List<String> out = new ArrayList<>();
        try {
            BundleReader r = BundleReader.open(new ByteArrayInputStream(bundle), ExchangeLimits.defaults()).raw();
            for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
                p.payloadBytes();
                out.add(p.kind());
            }
        } catch (Exception e) {
            return null;
        }
        return out;
    }

    @Test
    void getbundlePartOrderMatchesRealHg() throws Exception {
        Map<String, Object> root = Json.map(Vectors.json("S05", "expected.json.xz"));
        RepoBundle repos = Vectors.bundle("S05", "repos.tar.xz");
        int compared = 0;
        List<String> bad = new ArrayList<>();
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (Json.str(sc.get("repo")).equals("X-tree") || name.startsWith("w1-cfg-narrow")) {
                continue;
            }
            WireReplay.Scene scene = WireReplay.unpack(sc, repos);
            try {
                OpenRepo repo = WireReplay.open(scene.repo());
                WireServer server = new WireServer(repo, new WireOptions());
                String transport = Json.str(sc.get("transport"));
                List<Object> steps = Json.list(sc.get("steps"));
                for (int i = 0; i < steps.size(); i++) {
                    Map<String, Object> step = Json.map(steps.get(i));
                    boolean getbundle = Json.str(step.get("cmd")).equals("getbundle");
                    WireReplay.Got got = null;
                    try {
                        got = WireReplay.call(server, step, transport);
                    } catch (Throwable t) {
                        continue; // write steps and the like belong to the existing replay test
                    }
                    if (!getbundle || "record".equals(step.get("level")) || !Json.str(step.get("kind")).equals("stream")
                            || !got.kind().equals("stream")) {
                        continue;
                    }
                    List<String> want = kinds(Base64.getDecoder().decode(Json.str(step.get("data"))));
                    // hg appends hgtagsfnodes last only when its own cache holds the fnode of the head (it is absent from earlier requests of the same scene and present
                    // in later ones). It is an advisory part not determined by repository content alone, and this server does not put it in getbundle responses, so it is dropped from the expectation before comparing
                    if (want != null) {
                        want = new ArrayList<>(want);
                        want.remove("hgtagsfnodes");
                    }
                    List<String> have = kinds(got.data());
                    if (want == null || have == null) {
                        continue;
                    }
                    compared++;
                    if (!want.equals(have)) {
                        bad.add(name + "#" + i + " hg=" + want + " ours=" + have);
                    }
                }
            } finally {
                SafeFiles.deleteTree(scene.work());
            }
        }
        System.out.println("S05 getbundle 파트 순서: " + compared + "건 견줌, 어긋남 " + bad.size());
        bad.stream().limit(20).forEach(System.out::println);
        assertThat(compared).isGreaterThan(50);
        assertThat(bad).isEmpty();
    }
}
