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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.hooks.HookEnvSpec.Origin;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.Vectors;

/** 정답 hooks, hooks-lock 의 기록(hg 가 훅 안에서 본 환경)과 8.3 표, HG_URL, HG_VALUES 의 모양을 맞춘다. */
class HookEnvVectorTest {
    private static List<Map<String, Object>> scenarios() throws Exception {
        List<Map<String, Object>> all = new ArrayList<>(Vectors.jsonl("S03", "hooks.jsonl.xz"));
        all.addAll(Vectors.jsonl("S03", "hooks-lock.jsonl.xz"));
        return all;
    }

    private static List<Map<String, Object>> events(Map<String, Object> sc) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.list(Json.map(sc.get("expect")).get("hooks"))) {
            out.add(Json.map(o));
        }
        return out;
    }

    private static Map<String, Object> env(Map<String, Object> event) {
        return Json.map(event.get("env"));
    }

    @Test
    void 기록된_모든_훅_환경은_표의_세_갈래_가운데_하나로_설명된다() throws Exception {
        List<String> unexplained = new ArrayList<>();
        int total = 0;
        for (Map<String, Object> sc : scenarios()) {
            for (Map<String, Object> e : events(sc)) {
                String type = (String) e.get("hook");
                if (type.equals("prewlock") || type.equals("prelock")) {
                    continue; // 트랜잭션 안의 부가 호출(B-4)은 따르지 않는다
                }
                Set<String> names = new HashSet<>();
                for (String k : env(e).keySet()) {
                    if (!k.equals("HG_HOOKNAME") && !k.equals("HG_HOOKTYPE")) {
                        names.add(k.substring(3));
                    }
                }
                total++;
                boolean ok = false;
                for (Origin o : Origin.values()) {
                    ok |= HookEnvSpec.matches(type, o, names);
                }
                if (!ok) {
                    unexplained.add(sc.get("id") + " " + type + " " + new java.util.TreeSet<>(names));
                }
            }
        }
        assertThat(total).isGreaterThan(1000);
        assertThat(unexplained).as("설명되지 않은 %d건", unexplained.size()).isEmpty();
    }

    /** S03 8.3 표의 줄 21개: 표의 훅 줄 21개를 저마다 정답 장면이 지나간다(값 대조는 {@code S03HooksVectorTest}). */
    @Test
    void S03_8_3_표의_모든_훅_줄이_정답_장면에_있다() throws Exception {
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> sc : scenarios()) {
            for (Map<String, Object> e : events(sc)) {
                seen.add((String) e.get("hook"));
            }
        }
        assertThat(seen).contains("pretxnopen", "prechangegroup", "pretxnchangegroup", "prepushkey", "pretxnclose-bookmark",
                "pretxnclose-phase", "pretxnclose", "txnabort", "pushkey", "txnclose-bookmark", "txnclose-phase", "txnclose",
                "changegroup", "incoming", "preoutgoing", "outgoing", "prelistkeys", "listkeys", "prewlock", "prelock",
                "pretransmit-inline-clone-bundle");
    }

    @Test
    void 표에_없는_변수를_더하거나_필수_변수를_빼면_맞지_않는다() {
        assertThat(HookEnvSpec.matches("pretxnopen", Origin.WIRE, Set.of("TXNID", "TXNNAME"))).isTrue();
        assertThat(HookEnvSpec.matches("pretxnopen", Origin.WIRE, Set.of("TXNID"))).isFalse();
        assertThat(HookEnvSpec.matches("pretxnopen", Origin.WIRE, Set.of("TXNID", "TXNNAME", "NODE"))).isFalse();
        assertThat(HookEnvSpec.matches("prelistkeys", Origin.LIBRARY, Set.of("NAMESPACE"))).as("표에서 -").isFalse();
        assertThat(HookEnvSpec.matches("prelock", Origin.LIBRARY, Set.of())).isTrue();
        assertThat(HookEnvSpec.matches("nosuch", Origin.WIRE, Set.of())).isFalse();
    }

    @Test
    void HG_URL_의_모양은_기록과_같다() throws Exception {
        int http = 0;
        int ssh = 0;
        for (Map<String, Object> sc : scenarios()) {
            for (Map<String, Object> e : events(sc)) {
                Object url = env(e).get("HG_URL");
                if ("remote:http:127.0.0.1:".equals(url)) {
                    assertThat(HookUrls.http("127.0.0.1", null)).isEqualTo(url);
                    http++;
                } else if ("remote:ssh:10.1.2.3".equals(url)) {
                    assertThat(HookUrls.ssh("10.1.2.3 1000 22")).isEqualTo(url);
                    ssh++;
                }
            }
        }
        assertThat(http).isGreaterThan(10);
        assertThat(ssh).isGreaterThan(10);
    }

    @Test
    void H10_HTTP_의_주소와_사용자는_퍼센트_인코딩하고_SSH_의_주소는_하지_않는다() {
        assertThat(HookUrls.http("::1", null)).isEqualTo("remote:http:%3A%3A1:");
        assertThat(HookUrls.http("127.0.0.1", "kim user:x@y/한")).isEqualTo("remote:http:127.0.0.1:kim%20user%3Ax%40y/%ED%95%9C");
        assertThat(HookUrls.http("a-b_c.d~e/f", "")).isEqualTo("remote:http:a-b_c.d~e/f:");
        assertThat(HookUrls.ssh("fe80::1%eth0 1 2")).isEqualTo("remote:ssh:fe80::1%eth0");
        assertThat(HookUrls.ssh(null)).isEqualTo("remote:ssh:");
        assertThat(HookUrls.ssh("")).isEqualTo("remote:ssh:");
    }

    /** 파이썬 사전 표기({@code {'k': 'v', ...}})를 맵으로 풀어 되돌리는 시험용 해석기. */
    private static Map<String, String> parseDict(String text) {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        java.util.regex.Matcher mt = java.util.regex.Pattern.compile("'([^']*)': '([^']*)'").matcher(text);
        while (mt.find()) {
            m.put(mt.group(1), mt.group(2));
        }
        return m;
    }

    @Test
    void HG_VALUES_의_사전_표기는_기록과_글자까지_같다() throws Exception {
        int n = 0;
        for (Map<String, Object> sc : scenarios()) {
            for (Map<String, Object> e : events(sc)) {
                Object v = env(e).get("HG_VALUES");
                if (v != null) {
                    n++;
                    assertThat(HookValues.listkeys(parseDict((String) v), k -> false)).isEqualTo(v);
                }
            }
        }
        assertThat(n).isGreaterThan(20);
    }

    @Test
    void H9a_교환에서_제외한_이름은_HG_VALUES_에도_보이지_않는다() {
        Map<String, String> values = new java.util.LinkedHashMap<>();
        values.put("main", "a".repeat(40));
        values.put("secret-bm", "b".repeat(40));
        values.put("old", "c".repeat(40));
        String shown = HookValues.listkeys(values, k -> k.startsWith("secret"));
        assertThat(shown).isEqualTo("{'main': '" + "a".repeat(40) + "', 'old': '" + "c".repeat(40) + "'}");
        assertThat(HookValues.listkeys(Map.of(), k -> false)).isEqualTo("{}");
    }

    /** R3b1-03, 실제 hg 7.2 관찰: 늘 작은따옴표, 작은따옴표만 \'로, 역슬래시, 큰따옴표, 탭은 그대로, 제어 문자와 비 ASCII 는 바이트마다 \xNN. */
    @Test
    void 파이썬_문자열_표기는_실제_hg_관찰을_따른다() {
        assertThat(HookValues.listkeys(Map.of("it's", "v"), k -> false)).isEqualTo("{'it\\'s': 'v'}");
        assertThat(HookValues.listkeys(Map.of("a\\b", "x"), k -> false)).isEqualTo("{'a\\b': 'x'}");
        assertThat(HookValues.listkeys(Map.of("a\\\\", "x"), k -> false)).isEqualTo("{'a\\\\': 'x'}");
        assertThat(HookValues.listkeys(Map.of("q'\"r", "x"), k -> false)).isEqualTo("{'q\\'\"r': 'x'}");
        assertThat(HookValues.listkeys(Map.of("t\tb", "x"), k -> false)).isEqualTo("{'t\tb': 'x'}");
        assertThat(HookValues.listkeys(Map.of("c\u0001d", "x"), k -> false)).isEqualTo("{'c\\x01d': 'x'}");
        assertThat(HookValues.listkeys(Map.of("v\u000bb", "x"), k -> false)).isEqualTo("{'v\\x0bb': 'x'}");
        assertThat(HookValues.listkeys(Map.of("e\u001bb", "x"), k -> false)).isEqualTo("{'e\\x1bb': 'x'}");
        assertThat(HookValues.listkeys(Map.of("del\u007fx", "x"), k -> false)).isEqualTo("{'del\\x7fx': 'x'}");
        assertThat(HookValues.listkeys(Map.of("\u00e9", "x"), k -> false)).isEqualTo("{'\\xc3\\xa9': 'x'}");
        assertThat(HookValues.listkeys(Map.of("emoji\ud83d\ude00", "x"), k -> false)).isEqualTo("{'emoji\\xf0\\x9f\\x98\\x80': 'x'}");
        // 바이트 순서: 큰따옴표 < 작은따옴표 < 역슬래시 < 소문자 < 비 ASCII
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("\u00e9", "1");
        m.put("nl", "2");
        m.put("a\\b", "3");
        m.put("a'b", "4");
        m.put("a\"b", "5");
        assertThat(HookValues.listkeys(m, k -> false)).isEqualTo("{'a\"b': '5', 'a\\'b': '4', 'a\\b': '3', 'nl': '2', '\\xc3\\xa9': '1'}");
    }

    @Test
    void H15_pushvars_는_서버가_허용했을_때만_HG_USERVAR_대문자로_간다() {
        Map<String, String> client = new java.util.LinkedHashMap<>();
        client.put("reason", "hotfix");
        client.put("Ticket", "A-1");
        assertThat(HookValues.pushvars(client, true)).containsOnly(Map.entry("HG_USERVAR_REASON", "hotfix"),
                Map.entry("HG_USERVAR_TICKET", "A-1"));
        assertThat(HookValues.pushvars(client, false)).isEmpty();
    }

    /** 실제 hg 7.2 관찰: 키가 [A-Za-z0-9_]* 가 아니면 그 pushvar 만 훅 환경에서 빠진다(등호, NUL, 공백, 점, 빼기, 비 ASCII). */
    @Test
    void H15_pushvars_의_이름이_될_수_없는_키는_빠지고_나머지는_간다() {
        Map<String, String> client = new java.util.LinkedHashMap<>();
        client.put("ok", "1");
        client.put("a=b", "2");
        client.put("a\0b", "3");
        client.put("a b", "4");
        client.put("a-b", "5");
        client.put("a.b", "6");
        client.put("\u00e9", "7");
        client.put("\u00df", "8");
        client.put("x_1", "9");
        client.put("", "10");
        assertThat(HookValues.pushvars(client, true)).containsOnly(Map.entry("HG_USERVAR_OK", "1"),
                Map.entry("HG_USERVAR_X_1", "9"), Map.entry("HG_USERVAR_", "10"));
    }
}
