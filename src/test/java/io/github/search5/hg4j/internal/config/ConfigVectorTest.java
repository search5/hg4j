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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** The 588 reference cases of S03 section 2, config.jsonl.xz (C-1 to C-15, C-21 to C-23, and the share setting C-4a). */
class ConfigVectorTest {
    private static boolean rootOwned(Path p) {
        try {
            return Files.exists(p) && "root".equals(Files.getOwner(p).getName()) && !"root".equals(System.getProperty("user.name"));
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void 설정_588건의_값과_오류와_신뢰_경고가_정답과_같다() throws Exception {
        List<Map<String, Object>> cases = Vectors.jsonl("S03", "config.jsonl.xz");
        assertThat(cases).hasSize(588);
        List<String> wrong = new ArrayList<>();
        int skipped = 0;
        int errors = 0;
        for (Map<String, Object> c : cases) {
            Object need = c.get("needs_root_file");
            if (need != null && !rootOwned(Path.of((String) need))) {
                skipped++;
                continue;
            }
            Path d = SafeFiles.newTempDir("cfg");
            try {
                String why = runCase(c, d);
                if (c.get("expect") instanceof Map<?, ?> e && e.containsKey("error")) {
                    errors++;
                }
                if (why != null) {
                    wrong.add(c.get("id") + ": " + why);
                }
            } finally {
                SafeFiles.deleteTree(d);
            }
        }
        assertThat(skipped).as("root 소유 파일이 없으면 신뢰 장면 7건을 건너뜀")
                .isEqualTo(rootOwned(Path.of("/etc/mercurial/hgrc.d/cacerts.rc")) ? 0 : 7);
        assertThat(errors).isEqualTo(278);
        assertThat(wrong).as("틀린 %d건", wrong.size()).isEmpty();
    }

    private static String runCase(Map<String, Object> c, Path d) throws IOException {
        Files.createDirectories(d.resolve("repo/.hg/store"));
        Files.writeString(d.resolve("repo/.hg/requires"), "share-safe\n");
        Files.writeString(d.resolve("repo/.hg/store/requires"), "dotencode\nfncache\ngeneraldelta\nrevlogv1\nstore\n");
        for (Map.Entry<String, Object> f : Json.map(c.get("files")).entrySet()) {
            Path p = d.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, ((String) f.getValue()).getBytes(StandardCharsets.UTF_8));
        }
        if (c.get("links") != null) {
            for (Map.Entry<String, Object> l : Json.map(c.get("links")).entrySet()) {
                Files.createSymbolicLink(d.resolve(l.getKey()), Path.of((String) l.getValue()));
            }
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (c.get("env") != null) {
            for (Map.Entry<String, Object> e : Json.map(c.get("env")).entrySet()) {
                env.put(e.getKey(), ((String) e.getValue()).replace("$D", d.toString()));
            }
        }
        List<String> rc = new ArrayList<>();
        if (c.get("rc") != null) {
            for (Object x : Json.list(c.get("rc"))) {
                rc.add(d.resolve((String) x).toString());
            }
        }
        env.put("HGRCPATH", String.join(":", rc));
        Map<String, Object> want = Json.map(c.get("expect"));
        try {
            ConfigLoader.Result r = ConfigLoader.load(env, d.resolve("repo"));
            if (want.containsKey("error")) {
                return "오류가 나야 함: " + want.get("error");
            }
            Map<String, String> got = r.config().asMap();
            Map<String, String> exp = new LinkedHashMap<>();
            for (Object o : Json.list(want.get("items"))) {
                List<Object> kv = Json.list(o);
                exp.put((String) kv.get(0), (String) kv.get(1));
            }
            if (!got.equals(exp)) {
                return "값 기대 " + exp + " 실제 " + got;
            }
            boolean warned = !r.warnings().isEmpty();
            boolean wantWarn = want.containsKey("warnings");
            if (warned != wantWarn) {
                return "경고 기대 " + want.get("warnings") + " 실제 " + r.warnings();
            }
            if (wantWarn) {
                List<String> gw = new ArrayList<>();
                for (String w : r.warnings()) {
                    gw.add(w.replace(d.toString(), "$D"));
                }
                if (!gw.equals(Json.list(want.get("warnings")))) {
                    return "경고 글 기대 " + want.get("warnings") + " 실제 " + gw;
                }
            }
            return null;
        } catch (RepoFormatException e) {
            if (!want.containsKey("error")) {
                return "오류가 나면 안 됨: " + e.getMessage();
            }
            String msg = e.getMessage().replace(d.toString(), "$D");
            if (e.kind() != HgErrorKind.CONFIG) {
                return "종류 " + e.kind();
            }
            return msg.equals(want.get("error")) ? null : "오류 글 기대 " + want.get("error") + " 실제 " + msg;
        }
    }
}
