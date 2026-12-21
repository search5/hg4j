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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Parsing of remote URLs (S08 section 3, R-10, R-13, R-13a, R-14a). */
class RemoteUrlTest {
    @Test
    void parsesHttpParts() throws Exception {
        RemoteUrl u = RemoteUrl.parse("http://u:p%40ss@Example.org:8080/a/b#feat");
        assertThat(u.scheme()).isEqualTo("http");
        assertThat(u.user()).isEqualTo("u");
        assertThat(u.password()).isEqualTo("p@ss");
        assertThat(u.host()).isEqualTo("Example.org"); // the host of an http URL is kept as written (S08 R-17, R-20)
        assertThat(u.port()).isEqualTo(8080);
        assertThat(u.path()).isEqualTo("/a/b");
        assertThat(u.fragment()).isEqualTo("feat");
    }

    @Test
    void defaultPortsAndRootPath() throws Exception {
        assertThat(RemoteUrl.parse("http://h").port()).isEqualTo(80);
        assertThat(RemoteUrl.parse("https://h").port()).isEqualTo(443);
        assertThat(RemoteUrl.parse("https://h").path()).isEqualTo("/");
        assertThat(RemoteUrl.parse("ssh://h/x").port()).isEqualTo(22);
    }

    @Test
    void displayHidesThePassword() throws Exception {
        RemoteUrl u = RemoteUrl.parse("http://u:secret-pw@h:81/r#frag");
        assertThat(u.display()).isEqualTo("http://u:***@h:81/r").doesNotContain("secret-pw");
    }

    @Test
    void sshPathsFollowTheRemoteCommandRule() throws Exception {
        assertThat(RemoteUrl.parse("ssh://u@h:2222/rel").path()).isEqualTo("rel");
        assertThat(RemoteUrl.parse("ssh://h//abs/x").path()).isEqualTo("/abs/x");
        assertThat(RemoteUrl.parse("ssh://h").path()).isEqualTo(".");
        assertThat(RemoteUrl.parse("ssh://u@h:2222/rel").user()).isEqualTo("u");
        assertThat(RemoteUrl.parse("ssh://u@h:2222/rel").port()).isEqualTo(2222);
    }

    @Test
    void ipv6LiteralKeepsNoBrackets() throws Exception {
        RemoteUrl u = RemoteUrl.parse("http://[::1]:8000/");
        assertThat(u.host()).isEqualTo("::1");
        assertThat(u.port()).isEqualTo(8000);
    }

    @Test
    void hostIsTheTextAfterTheLastAtSign() throws Exception {
        assertThat(RemoteUrl.parse("http://example.com@127.0.0.1:81/").host()).isEqualTo("127.0.0.1");
        // text after # does not take part in host detection
        assertThat(RemoteUrl.parse("http://127.0.0.1:81#@example.com/").host()).isEqualTo("127.0.0.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://h/r?cmd=heads", "https://h/?token=x", "http://h/r?", "http://h/a b", "http://h/a\nb",
            "http://h/a\u0000b", "http://h:0/", "http://h:70000/", "http://h:x/", "http://:80/", "git://h/r", "ftp://h/r",
            "ssh://-oProxyCommand=x/x", "ssh://%2DoProxyCommand=x/x", "ssh://-oProxyCommand=x@127.0.0.1/src",
            "ssh://::1/x", "ssh://[::1/x", "ssh://u@fe80::1/x", "ssh://h/a%0Ab", "ssh://h/a%00b", "ssh://h:abc/x", "ssh://h:0/x", "ssh://us er@h/x", "ssh://u@h%20x/y"})
    void rejectsUnsafeAddresses(String text) {
        assertThatThrownBy(() -> RemoteUrl.parse(text)).isInstanceOf(RemoteException.class)
                .satisfies(e -> assertThat(((RemoteException) e).kind()).isEqualTo(HgErrorKind.USAGE));
    }
}
