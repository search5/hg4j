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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** The 76 reference cases of S03 section 7, caps.jsonl.xz: the advertised capabilities for each setting (compared with the same deferred-word substitution rule as the replayer). */
class ServerCapabilitiesVectorTest {
    private static final Set<String> DEFAULT_REQUIRES = Set.of("share-safe", "dotencode", "fncache", "generaldelta",
            "revlog-compression-zstd", "revlogv1", "sparserevlog", "store");
    /** Deferred features (D-4): these words are removed from, or replaced in, the hg record to form the expected value. */
    private static final Map<String, String> HELD = Map.of(
            "httppostargs", "", "exp-narrow-1", "", "b2:obsmarkers=V0,V1", "",
            "b2:stream=v2,v3-exp", "b2:stream=v2", "b2:changegroup=01,02,03,04", "b2:changegroup=01,02,03");

    private static Set<String> tokens(String body) {
        Set<String> out = new TreeSet<>();
        for (String t : body.split(" +")) {
            if (t.startsWith("bundle2=")) {
                for (String l : URLDecoder.decode(t.substring(8).replace("+", "%2B"), StandardCharsets.UTF_8).split("\n")) {
                    out.add("b2:" + l);
                }
            } else if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    @Test
    void 광고_76건에서_트리_저장소_2건을_뺀_74건이_정답과_같다() throws Exception {
        List<Map<String, Object>> cases = Vectors.jsonl("S03", "caps.jsonl.xz");
        assertThat(cases).hasSize(76);
        Set<String> defaultB2 = new TreeSet<>();
        for (String t : tokens((String) Json.map(Json.list(cases.get(0).get("expect")).get(0)).get("body"))) {
            if (t.startsWith("b2:")) {
                defaultB2.add(t);
            }
        }
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        Path d = SafeFiles.newTempDir("caps");
        try {
            for (Map<String, Object> c : cases) {
                if ("tree".equals(c.get("repo"))) {
                    continue; // treemanifest is deferred
                }
                checked++;
                Path hgrc = d.resolve("hgrc");
                Files.write(hgrc, ((String) c.get("hgrc")).getBytes(StandardCharsets.UTF_8));
                ConfigSet cfg = ConfigLoader.load(Map.of("HGRCPATH", hgrc.toString()), null).config();
                boolean secret = "secret".equals(c.get("repo"));
                RepoFacts facts = new RepoFacts(DEFAULT_REQUIRES, secret, false, false, Boolean.TRUE.equals(c.get("clonebundles")));
                Set<String> got = tokens(ServerCapabilities.body(cfg, facts, ServerCapabilities.Transport.HTTP));
                Set<String> want = new TreeSet<>();
                for (String t : tokens((String) Json.map(Json.list(c.get("expect")).get(0)).get("body"))) {
                    String m = HELD.getOrDefault(t, t);
                    if (!m.isEmpty()) {
                        want.add(m);
                    }
                }
                if ("cap-experimental.bundle2-advertise=false".equals(c.get("id"))) {
                    want.addAll(defaultB2);
                }
                if (!got.equals(want)) {
                    Set<String> missing = new TreeSet<>(want);
                    missing.removeAll(got);
                    Set<String> extra = new TreeSet<>(got);
                    extra.removeAll(want);
                    wrong.add(c.get("id") + " 빠짐 " + missing + " 넘침 " + extra);
                }
            }
        } finally {
            SafeFiles.deleteTree(d);
        }
        assertThat(checked).isEqualTo(74);
        assertThat(wrong).as("틀린 %d건", wrong.size()).isEmpty();
    }
}
