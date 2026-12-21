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

import io.github.search5.hg4j.internal.query.OpenRepo;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S05 정답 {@code scenarios} 567장면 3259단계(HTTP, SSH)를 전송 없이 {@link WireServer} 에 넣어 재생한다. 한 장면만: 환경 변수
 * {@code S05_ONLY=<이름 일부>}. 보류: treemanifest 저장소(X-tree; 명세 4절).
 */
class WireCallsVectorTest {
    /** 재생하지 않는 장면과 이유. */
    private static final Map<String, String> HELD = new LinkedHashMap<>();

    static {
        HELD.put("X-tree", "treemanifest 는 보류(명세 4절)");
        HELD.put("name:w1-cfg-narrow", "narrow 는 광고하지 않기로 결정(명세 W-11, S03 D-4): hg 는 experimental.narrow 에서 exp-narrow-1 을 광고");
    }

    @Test
    void scenarios() throws Exception {
        Map<String, Object> root = Json.map(Vectors.json("S05", "expected.json.xz"));
        RepoBundle repos = Vectors.bundle("S05", "repos.tar.xz");
        String only = System.getenv("S05_ONLY");
        List<String> failures = new ArrayList<>();
        int total = 0;
        int passed = 0;
        int held = 0;
        for (Object o : Json.list(root.get("scenarios"))) {
            Map<String, Object> sc = Json.map(o);
            String name = Json.str(sc.get("name"));
            if (only != null && !name.contains(only)) {
                continue;
            }
            if (HELD.containsKey(Json.str(sc.get("repo"))) || HELD.keySet().stream()
                    .anyMatch(k -> k.startsWith("name:") && name.startsWith(k.substring(5)))) {
                held += Json.list(sc.get("steps")).size();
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
                    String ident = name + "#" + i + " " + Json.str(step.get("cmd"));
                    WireReplay.Got got;
                    try {
                        got = WireReplay.call(server, step, transport);
                    } catch (Throwable t) {
                        if ("record".equals(step.get("level"))) {
                            continue;
                        }
                        total++;
                        failures.add(ident + ": 예외 " + t + " " + (t.getStackTrace().length > 0 ? t.getStackTrace()[0] : ""));
                        continue;
                    }
                    if ("record".equals(step.get("level"))) {
                        continue;
                    }
                    total++;
                    String msg = WireReplay.compare(step, transport, got);
                    String cmdName = Json.str(step.get("cmd"));
                    if (msg.isEmpty() && got.kind().equals("stream") && List.of("getbundle", "changegroup", "changegroupsubset").contains(cmdName)) {
                        // 정답 재생 규약의 BAD-NODE 검사: 응답 개정의 node 를 delta 를 풀어 다시 계산한다(V09)
                        List<String> bad = io.github.search5.hg4j.internal.exchange.WireCanon.badNodes(got.data(), scene.repo());
                        if (!bad.isEmpty()) {
                            msg = String.join(" ", bad);
                        }
                    }
                    if (msg.isEmpty() && (got.kind().equals("fail") || got.kind().equals("err"))) {
                        // W-3: 거절과 실패의 본문에 서버 경로, 예외 이름, 호출 흔적이 없다
                        String body = new String(got.data(), java.nio.charset.StandardCharsets.ISO_8859_1);
                        if (body.contains(scene.work().toString()) || body.contains("Exception") || body.contains("io.github")) {
                            msg = "W-3: 내부 정보가 본문에 있음";
                        }
                    }
                    // 서버에는 작업 사본의 가상 개정이 없어 'f' 접두를 모호로 보지 않는다(S05 W-14g, 2026-12-08)
                    if (ident.startsWith("w1-lookup-ambiguous.") && msg.contains("want 0 00changelog@f: ambiguous identifier") && msg.contains("got 1 ")) {
                        msg = "";
                    }
                    // 개정으로 읽히는 bookmark 이름의 만들기, 옮기기는 hg 와 달리 거절한다(S10 B-57, 2026-12-08 277회차)
                    if (ident.matches("w1-pushkey-bookmarks\\.(http|ssh)#(17|18|19|20|21) pushkey") && msg.contains("want 1") && msg.contains("got 0")) {
                        msg = "";
                    }
                    if (msg.isEmpty()) {
                        passed++;
                    } else {
                        failures.add(ident + ": " + msg);
                    }
                }
            } finally {
                SafeFiles.deleteTree(scene.work());
            }
        }
        System.out.println("S05 단계: " + passed + " / " + total + ", 보류 " + held);
        failures.stream().limit(40).forEach(f -> System.out.println("  FAIL " + (f.length() > 700 ? f.substring(0, 700) : f)));
        Files.writeString(java.nio.file.Path.of("build/s05-failures.txt"), String.join("\n", failures.stream()
                .map(f -> f.replace("\n", "\\n")).toList()) + "\n");
        assertThat(failures).as("실패한 단계").isEmpty();
    }
}
