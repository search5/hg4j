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
 * {@code [http_proxy]} 의 우회 규칙(S08 R-17). 실제 hg 7.2 를 가짜 proxy 앞에서 관찰한 것(2026-12-04):
 * 정확히 {@code localhost} 와 {@code 127.0.0.1} 은 {@code no} 가 비어 있어도 proxy 를 거치지 않고(대소문자를 바꾼
 * {@code LOCALHOST}, {@code localhost.localdomain}, {@code ::1}, {@code 127.1} 은 거침), {@code always} 가 참이면 그것도
 * {@code no} 도 무시하고 항상 거친다. {@code no} 는 쉼표나 공백으로 나누고 항목은 소문자로 보며, host 와 같거나 항목이
 * 점으로 시작하는 접미사일 때 일치한다(포트, 대괄호, {@code *}, 점 없는 접미사는 일치하지 않음).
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
        // 큰 글자 host 는 목록에 맞지 않는다(hg 는 host 를 그대로 비교)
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
