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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code [auth]} 항목 고르기(S08 R-20 (3), ). 실제 hg 7.2 를 가짜 401 서버 앞에서 관찰한 것(2026-12-04):
 * 접두에 scheme 이 없으면 plain 글자 접두(대소문자 구분)이고 {@code schemes}(공백으로 나눈 낱말, 기본 {@code https})에 주소 scheme
 * 이 있어야 하며, {@code *} 도 마찬가지다. scheme 이 있는 접두는 host 와 port 가 같고 경로가 접두일 때만 맞고 {@code schemes} 는
 * 보지 않는다. 가장 긴 접두가 이기고 길이가 같으면 먼저 쓴 항목이 이긴다. 사용자 이름이 비었거나 없는 항목은 쓰지 않으며(비밀번호가 빈
 * 항목은 건너뛰지 않고 가장 길면 자격 없음으로 끝난다: ), 주소에 사용자가 있으면 같은 이름이거나 이름 없는 항목(주소의 사용자와 항목의 비밀번호)만 쓴다.
 */
class ConfigLoginTest {
    private static Login find(String url, String... kv) throws Exception {
        ConfigSet c = new ConfigSet();
        for (int i = 0; i < kv.length; i += 2) {
            c.set("auth", kv[i], kv[i + 1]);
        }
        return ConfigLogin.find(new EffectiveConfig(c, Map.of()), RemoteUrl.parse(url));
    }

    private static String user(Login l) {
        return l == null ? null : l.user() + ":" + l.password();
    }

    @Test
    void aSchemeLessPrefixNeedsSchemesAndDefaultsToHttpsOnly() throws Exception {
        String[] e = {"x.prefix", "h.example:8080", "x.username", "u", "x.password", "p"};
        assertThat(find("http://h.example:8080/r/", e)).isNull();
        assertThat(find("https://h.example:8080/r/", e)).isNotNull();
        String[] s = {"x.prefix", "h.example:8080", "x.username", "u", "x.password", "p", "x.schemes", "http"};
        assertThat(find("http://h.example:8080/r/", s)).isNotNull();
        assertThat(find("https://h.example:8080/r/", s)).isNull();
        for (String bad : new String[] {"HTTP", "http,https", "xhttpx"}) {
            assertThat(find("http://h.example:8080/r/", "x.prefix", "h.example:8080", "x.username", "u", "x.password", "p",
                    "x.schemes", bad)).as(bad).isNull();
        }
        assertThat(find("http://h.example:8080/r/", "x.prefix", "h.example:8080", "x.username", "u", "x.password", "p",
                "x.schemes", "https http")).isNotNull();
        assertThat(find("http://h.example:8080/r/", "x.prefix", "*", "x.username", "u", "x.password", "p")).isNull();
        assertThat(find("http://h.example:8080/r/", "x.prefix", "*", "x.username", "u", "x.password", "p", "x.schemes", "http"))
                .isNotNull();
    }

    @Test
    void aSchemeLessPrefixIsAPlainCaseSensitiveTextPrefix() throws Exception {
        String[] t = {"x.username", "u", "x.password", "p", "x.schemes", "http"};
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "h.example:80", t))).isNotNull();
        assertThat(find("http://h.example:8080/xy/", cat("x.prefix", "h.example:8080/x", t))).isNotNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "h.example:8080/X", t))).isNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "H.EXAMPLE", t))).isNull();
        assertThat(find("http://h.example/x/", cat("x.prefix", "h.example", t))).isNotNull();
    }

    @Test
    void aPrefixWithASchemeMatchesHostAndPortExactlyAndIgnoresSchemes() throws Exception {
        String[] t = {"x.username", "u", "x.password", "p", "x.schemes", "https"};
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example:8080", t))).isNotNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example:8080/x", t))).isNotNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example:8080/", t))).isNotNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example", t))).isNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example:808", t))).isNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example:8080/x/y", t))).isNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://h.example:8080/X", t))).isNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "HTTP://h.example:8080", t))).isNull();
        assertThat(find("http://h.example:8080/x/", cat("x.prefix", "http://*", t))).isNull();
        assertThat(find("https://h.example:8080/x/", cat("x.prefix", "http://h.example:8080", t))).isNull();
    }

    @Test
    void theLongestPrefixWinsAndTheFirstDefinedWinsATie() throws Exception {
        assertThat(user(find("http://h.example:8080/x/", "a.prefix", "h.example:8080", "a.username", "ua", "a.password", "pa",
                "a.schemes", "http", "b.prefix", "h.example:8080", "b.username", "ub", "b.password", "pb", "b.schemes", "http")))
                .isEqualTo("ua:pa");
        assertThat(user(find("http://h.example:8080/x/", "b.prefix", "h.example:8080", "b.username", "ub", "b.password", "pb",
                "b.schemes", "http", "a.prefix", "h.example:8080", "a.username", "ua", "a.password", "pa", "a.schemes", "http")))
                .isEqualTo("ub:pb");
        assertThat(user(find("http://h.example:8080/x/", "a.prefix", "*", "a.username", "ua", "a.password", "pa", "a.schemes", "http",
                "b.prefix", "h.example:8080", "b.username", "ub", "b.password", "pb", "b.schemes", "http"))).isEqualTo("ub:pb");
    }

    /** 실제 hg 7.2 관찰: 비밀번호가 빈(또는 없는) 항목도 접두가 가장 길면 뽑혀 자격 없음으로 끝나고 짧은 항목으로 내려가지 않는다. */
    @Test
    void anEntryWithAnEmptyPasswordStillWinsByPrefixLengthAndEndsWithoutCredentials() throws Exception {
        assertThat(find("http://h.example/r", "a.prefix", "h.example/r", "a.schemes", "http", "a.username", "u", "a.password", "",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q")).isNull();
        assertThat(find("http://h.example/r", "a.prefix", "h.example/r", "a.schemes", "http", "a.username", "u",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q")).isNull();
        assertThat(user(find("http://h.example/r", "a.prefix", "h.example", "a.schemes", "http", "a.username", "u", "a.password", "",
                "b.prefix", "h.example/r", "b.schemes", "http", "b.username", "v", "b.password", "q"))).isEqualTo("v:q");
        // 같은 길이면 먼저 쓴 항목이 이긴다: 먼저 쓴 쪽이 비밀번호가 비면 자격 없음
        assertThat(find("http://h.example/", "a.prefix", "h.example", "a.schemes", "http", "a.username", "u", "a.password", "",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q")).isNull();
        // 사용자 이름이 없거나 빈 항목은 건너뛰고 다음 항목이 쓰인다
        assertThat(user(find("http://h.example/", "a.prefix", "h.example", "a.schemes", "http", "a.password", "p",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q"))).isEqualTo("v:q");
        assertThat(user(find("http://h.example/", "a.prefix", "h.example", "a.schemes", "http", "a.username", "", "a.password", "p",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q"))).isEqualTo("v:q");
    }

    @Test
    void emptyOrMissingCredentialsDisqualifyAnEntry() throws Exception {
        assertThat(find("http://h.example/", "x.prefix", "h.example", "x.schemes", "http", "x.username", "u")).isNull();
        assertThat(find("http://h.example/", "x.prefix", "h.example", "x.schemes", "http", "x.username", "u", "x.password", ""))
                .isNull();
        assertThat(find("http://h.example/", "x.prefix", "h.example", "x.schemes", "http", "x.username", "", "x.password", "p"))
                .isNull();
        assertThat(find("http://h.example/", "x.prefix", "h.example", "x.schemes", "http", "x.password", "p")).isNull();
    }

    @Test
    void aUserInTheAddressPicksTheSameNamedOrUnnamedEntry() throws Exception {
        String[] e = {"a.prefix", "h.example", "a.schemes", "http", "a.username", "ua", "a.password", "pa", "b.prefix", "h.example",
            "b.schemes", "http", "b.username", "zz", "b.password", "pz"};
        assertThat(user(find("http://zz@h.example/", e))).isEqualTo("zz:pz");
        assertThat(find("http://other@h.example/", e)).isNull();
        assertThat(user(find("http://zz@h.example/", "a.prefix", "h.example", "a.schemes", "http", "a.password", "pa")))
                .isEqualTo("zz:pa");
        assertThat(find("http://h.example/", "a.prefix", "h.example", "a.schemes", "http", "a.password", "pa")).isNull();
    }

    private static String[] cat(String k, String v, String[] rest) {
        String[] out = new String[rest.length + 2];
        out[0] = k;
        out[1] = v;
        System.arraycopy(rest, 0, out, 2, rest.length);
        return out;
    }

    /** 실제 hg 7.2 관찰(2026-12-04, 가짜 401 서버): username 은 $X, ${X}, 앞의 ~ 를 펼치고 모르는 변수와 가운데의 ~ 와 %X% 는 그대로, password 는 펼치지 않는다. */
    @Test
    void usernameExpandsEnvironmentVariablesFromTheEnvironmentMapButPasswordDoesNot() throws Exception {
        ConfigSet c = new ConfigSet();
        c.set("auth", "x.prefix", "http://h.example:8080");
        c.set("auth", "x.username", "$FOO/${FOO}/~/$NOPE/%HOME%");
        c.set("auth", "x.password", "$FOO");
        Login l = ConfigLogin.find(new EffectiveConfig(c, Map.of()), RemoteUrl.parse("http://h.example:8080/r/"),
                Map.of("FOO", "bar", "HOME", "/home/zz"));
        assertThat(l.user()).isEqualTo("bar/bar/~/$NOPE/%HOME%");
        assertThat(l.password()).isEqualTo("$FOO");
        c.set("auth", "x.username", "~/q");
        assertThat(ConfigLogin.find(new EffectiveConfig(c, Map.of()), RemoteUrl.parse("http://h.example:8080/r/"),
                Map.of("HOME", "/home/zz")).user()).isEqualTo("/home/zz/q");
        // 환경 map 이 없으면(프로세스 환경을 읽지 않음) 펼치지 않는다
        assertThat(ConfigLogin.find(new EffectiveConfig(c, Map.of()), RemoteUrl.parse("http://h.example:8080/r/")).user())
                .isEqualTo("~/q");
    }
}
