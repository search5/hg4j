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
 * Selection of an {@code [auth]} entry (S08 R-20 (3)). Observed with real hg 7.2 in front of a fake 401 server:
 * a prefix without a scheme is a plain case-sensitive text prefix, and the URL scheme must appear in {@code schemes} (space-separated words,
 * default {@code https}); the same holds for {@code *}. A prefix with a scheme matches only when host and port are equal and the path starts
 * with the prefix path; {@code schemes} is then ignored. The longest prefix wins, and on equal length the entry written first wins. An entry
 * with an empty or missing username is not used. An entry with an empty password is not skipped: if it has the longest prefix the result is
 * no credentials. When the URL carries a user, only entries with the same username, or without a username (taking the URL user and the entry
 * password), are used.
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

    /** Observed with real hg 7.2: an entry whose password is empty (or missing) is still selected when its prefix is longest, ending in no credentials rather than falling back to a shorter entry. */
    @Test
    void anEntryWithAnEmptyPasswordStillWinsByPrefixLengthAndEndsWithoutCredentials() throws Exception {
        assertThat(find("http://h.example/r", "a.prefix", "h.example/r", "a.schemes", "http", "a.username", "u", "a.password", "",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q")).isNull();
        assertThat(find("http://h.example/r", "a.prefix", "h.example/r", "a.schemes", "http", "a.username", "u",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q")).isNull();
        assertThat(user(find("http://h.example/r", "a.prefix", "h.example", "a.schemes", "http", "a.username", "u", "a.password", "",
                "b.prefix", "h.example/r", "b.schemes", "http", "b.username", "v", "b.password", "q"))).isEqualTo("v:q");
        // on equal prefix length the entry written first wins, so if it has no password the result is no credentials
        assertThat(find("http://h.example/", "a.prefix", "h.example", "a.schemes", "http", "a.username", "u", "a.password", "",
                "b.prefix", "h.example", "b.schemes", "http", "b.username", "v", "b.password", "q")).isNull();
        // an entry with a missing or empty username is skipped and the next entry is used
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

    /** Observed with real hg 7.2 against a fake 401 server: username expands {@code $X}, {@code ${X}} and a leading {@code ~}, while unknown variables, a {@code ~} in the middle and {@code %X%} stay literal; password is never expanded. */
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
        // without an environment map (the process environment is not read) nothing is expanded
        assertThat(ConfigLogin.find(new EffectiveConfig(c, Map.of()), RemoteUrl.parse("http://h.example:8080/r/")).user())
                .isEqualTo("~/q");
    }
}
