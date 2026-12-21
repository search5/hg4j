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

import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Bypass rules of {@code [http_proxy]} (S08 R-17). Observed with real hg 7.2 in front of a fake proxy:
 * exactly {@code localhost} and {@code 127.0.0.1} skip the proxy even when {@code no} is empty (case variants such as
 * {@code LOCALHOST}, {@code localhost.localdomain}, {@code ::1} and {@code 127.1} go through it), and when {@code always} is true the proxy is
 * always used, ignoring both that exemption and {@code no}. {@code no} is split on commas or whitespace and entries are lowercased; an entry
 * matches a host that equals it or ends with it when the entry starts with a dot (ports, brackets, {@code *} and dotless suffixes do not match).
 */
class ProxyBypassTest {
    private static RemoteSecurity with(String... kv) throws Exception {
        ConfigSet c = new ConfigSet();
        c.set("http_proxy", "host", "127.0.0.1:9");
        for (int i = 0; i < kv.length; i += 2) {
            c.set("http_proxy", kv[i], kv[i + 1]);
        }
        return RemoteSecurity.from(new EffectiveConfig(c, Map.of()));
    }

    @Test
    void localhostAndTheLoopbackAddressSkipTheProxyByThemselves() throws Exception {
        RemoteSecurity s = with();
        assertThat(s.usesProxy("localhost")).isFalse();
        assertThat(s.usesProxy("127.0.0.1")).isFalse();
        assertThat(s.usesProxy("LOCALHOST")).isTrue();
        assertThat(s.usesProxy("localhost.localdomain")).isTrue();
        assertThat(s.usesProxy("::1")).isTrue();
        assertThat(s.usesProxy("[::1]")).isTrue();
        assertThat(s.usesProxy("127.0.0.2")).isTrue();
        assertThat(s.usesProxy("127.1")).isTrue();
        assertThat(s.usesProxy("localhost.")).isTrue();
    }

    @Test
    void alwaysForcesTheProxyEvenForLocalhostAndTheNoList() throws Exception {
        RemoteSecurity s = with("always", "yes", "no", "127.0.0.2");
        assertThat(s.usesProxy("localhost")).isTrue();
        assertThat(s.usesProxy("127.0.0.1")).isTrue();
        assertThat(s.usesProxy("127.0.0.2")).isTrue();
        assertThat(with("always", "0", "no", "127.0.0.2").usesProxy("127.0.0.2")).isFalse();
        assertThat(with("always", "false").usesProxy("localhost")).isFalse();
    }

    @Test
    void aValueThatIsNotABooleanIsAConfigError() {
        assertThatThrownBy(() -> with("always", "maybe")).hasMessageContaining("always");
    }

    @Test
    void theNoListMatchesTheExactHostOrADotSuffix() throws Exception {
        RemoteSecurity s = with("no", " .LocalDomain , example.org\tfoo ");
        assertThat(s.usesProxy("localhost.localdomain")).isFalse();
        assertThat(s.usesProxy("example.org")).isFalse();
        assertThat(s.usesProxy("foo")).isFalse();
        assertThat(s.usesProxy("sub.example.org")).isTrue();
        assertThat(s.usesProxy("localdomain")).isTrue();
        assertThat(with("no", "LOCALHOST.LOCALDOMAIN").usesProxy("localhost.localdomain")).isFalse();
        // an upper-case host does not match the list (hg compares the host as given)
        assertThat(with("no", "dev-host").usesProxy("DEV-HOST")).isTrue();
        assertThat(with("no", "dev-host").usesProxy("dev-host")).isFalse();
    }

    @Test
    void portsBracketsStarsAndPartialSuffixesNeverMatch() throws Exception {
        assertThat(with("no", "127.0.0.2:18992").usesProxy("127.0.0.2")).isTrue();
        assertThat(with("no", "[::1]").usesProxy("[::1]")).isTrue();
        assertThat(with("no", "::1").usesProxy("::1")).isTrue();
        assertThat(with("no", "*").usesProxy("127.0.0.2")).isTrue();
        assertThat(with("no", "0.0.2").usesProxy("127.0.0.2")).isTrue();
        assertThat(with("no", "127.0.0.2.").usesProxy("127.0.0.2")).isTrue();
        assertThat(with("no", ".0.0.2").usesProxy("127.0.0.2")).isFalse();
        assertThat(with("no", "127.0.0.2;x").usesProxy("127.0.0.2")).isTrue();
    }
}
