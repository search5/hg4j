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

import io.github.search5.hg4j.internal.exchange.Bundle2Caps;
import io.github.search5.hg4j.internal.exchange.UrlQuote;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 원격 전송층의 작은 규칙들: 자기 기능 글(R-41), clone bundle 의 거름과 정렬(R-85, R-87, R-88), JSON, batch 인용. */
class RemoteUnitsTest {
    @Test
    void bundleCapsDoNotOfferRemoteChangegroupOrObsmarkers() {
        String caps = RemotePull.bundleCaps();
        assertThat(caps).startsWith("HG20,bundle2=");
        String body = new String(UrlQuote.unquote(caps.substring("HG20,bundle2=".length()).getBytes(StandardCharsets.ISO_8859_1)),
                StandardCharsets.ISO_8859_1);
        Map<String, List<String>> decoded = Bundle2Caps.decode(body);
        assertThat(decoded).containsKeys("HG20", "bookmarks", "changegroup", "checkheads", "digests", "error", "hgtagsfnodes",
                "listkeys", "phases", "pushkey", "stream", "delta-compression");
        assertThat(decoded).doesNotContainKeys("remote-changegroup", "obsmarkers");
        assertThat(decoded.get("changegroup")).containsExactly("01", "02", "03");
        assertThat(decoded.get("phases")).containsExactly("heads");
    }

    @Test
    void cloneBundleSelectionDropsUnusableEntriesAndKeepsManifestOrder() {
        String manifest = "http://h/a.hg BUNDLESPEC=xz-v2\n" // 모르는 압축
                + "ftp://h/b.hg BUNDLESPEC=gzip-v2\n" // 모르는 scheme
                + "largefile://abcdef BUNDLESPEC=gzip-v2\n" // 지원하지 않음(R-87)
                + "file:///x.hg BUNDLESPEC=gzip-v2\n" // 원격이 정한 주소는 http 와 https 뿐(R-31)
                + "http://h/s.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n" // stream 은 쓰지 않는다(R-88)
                + "http://h/c.hg BUNDLESPEC=gzip-v2 x=1\n" + "https://h/d.hg BUNDLESPEC=zstd-v2 x=2\n"
                + "peer-bundle-cache://in.hg BUNDLESPEC=bzip2-v1\n" + "http://h/e.hg\n";
        List<CloneBundleStep.Candidate> c = CloneBundleStep.selectText(manifest, List.of());
        assertThat(c).extracting(CloneBundleStep.Candidate::url).containsExactly("http://h/c.hg", "https://h/d.hg",
                "peer-bundle-cache://in.hg", "http://h/e.hg");
    }

    @Test
    void cloneBundlePreferencesReorderStably() {
        String manifest = "http://h/a.hg BUNDLESPEC=gzip-v2 x=1\nhttp://h/b.hg BUNDLESPEC=gzip-v2 x=2\nhttp://h/c.hg BUNDLESPEC=gzip-v2 x=2\n";
        assertThat(CloneBundleStep.selectText(manifest, List.of("x=2")))
                .extracting(CloneBundleStep.Candidate::url).containsExactly("http://h/b.hg", "http://h/c.hg", "http://h/a.hg");
        assertThat(CloneBundleStep.selectText(manifest, List.of("BUNDLESPEC=gzip-v2", "x=1")))
                .extracting(CloneBundleStep.Candidate::url).first().isEqualTo("http://h/a.hg");
    }

    @Test
    void miniJsonParsesLfsAnswersAndRefusesDeepOrBrokenInput() {
        Object o = MiniJson.parse("{\"objects\":[{\"oid\":\"ab\",\"size\":12,\"actions\":{\"download\":{\"href\":\"http://x/y\","
                + "\"header\":{\"Accept\":\"a\\u0042\"}}}},{\"oid\":\"cd\",\"error\":{\"code\":404,\"message\":\"no\"}}]}");
        assertThat(o).isInstanceOf(Map.class);
        assertThat(o.toString()).contains("aB").contains("404");
        assertThatThrownBy(() -> MiniJson.parse("[".repeat(100))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MiniJson.parse("{\"a\":")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MiniJson.parse("{} x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MiniJson.parse("\"a\nb\"")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void batchEscapingRoundTrips() {
        String raw = "a:b,c;d=e::";
        assertThat(WireClient.unescape(WireClient.escape(raw))).isEqualTo(raw);
        assertThat(WireClient.escape("x=1,y;z")).isEqualTo("x:e1:oy:sz");
        assertThat(WireClient.splitBatch("a:ob;c;:s".getBytes(StandardCharsets.ISO_8859_1))).containsExactly("a,b", "c", ";");
    }

    @Test
    void loginDoesNotPrintItsPassword() {
        assertThat(new Login("u", "secret-pw").toString()).doesNotContain("secret-pw");
    }

    @Test
    void streamCloneBundlesStayInTheListOnlyWhenStreamIsOn() {
        String manifest = "http://h/s1.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n" + "http://h/s2.hg BUNDLESPEC=none-v2%3Bstream%3Dv2%3Brequirements%253Drevlogv1\n"
                + "http://h/s3.hg BUNDLESPEC=none-streamv2\n" + "http://h/s4.hg BUNDLESPEC=gzip-v2%3Bstream%3Dv2\n" // 압축한 stream 은 쓰지 않음
                + "http://h/s5.hg BUNDLESPEC=none-packed1%3Brequirements%253Drevlogv1\n" // packed1 은 보류
                + "http://h/s6.hg BUNDLESPEC=none-v2%3Bstream%3Dv3-exp\n" + "http://h/c.hg BUNDLESPEC=gzip-v2\n";
        var entries = io.github.search5.hg4j.internal.exchange.ClonebundleManifest.parse(manifest.getBytes(StandardCharsets.ISO_8859_1));
        assertThat(CloneBundleStep.select(entries, List.of(), false)).extracting(CloneBundleStep.Candidate::url).containsExactly("http://h/c.hg");
        assertThat(CloneBundleStep.select(entries, List.of(), true)).extracting(CloneBundleStep.Candidate::url)
                .containsExactly("http://h/s1.hg", "http://h/s2.hg", "http://h/s3.hg", "http://h/c.hg");
    }

    @Test
    void requiredRamIsComparedWithTheInjectedPhysicalMemory() {
        String manifest = "http://h/a.hg REQUIREDRAM=708669604\nhttp://h/b.hg REQUIREDRAM=675%20M\nhttp://h/c.hg REQUIREDRAM=675M%20B\n"
                + "http://h/d.hg REQUIREDRAM=999G REQUIREDRAM=708669603\n";
        var entries = io.github.search5.hg4j.internal.exchange.ClonebundleManifest.parse(manifest.getBytes(StandardCharsets.ISO_8859_1));
        assertThat(CloneBundleStep.select(entries, List.of(), false, 1073741824L)).extracting(CloneBundleStep.Candidate::url)
                .containsExactly("http://h/b.hg", "http://h/d.hg");
    }

    /**
     * S08 R-85e, DIGEST 읽기(OBS-C3 재관찰, hg 7.2): 항목은 {@code 이름:16진} 이고 이름은 소문자 영숫자, 16진은 소문자 한 글자 이상이다.
     * 길이는 sha256(64)과 sha512(128)만 검사하고 md5, sha1, 모르는 이름의 값은 길이를 보지 않는다. 같은 이름이 다른 값으로 둘이면 줄을 빼고,
     * sha256 도 sha512 도 없으면 줄을 뺀다.
     */
    @Test
    void digestListFollowsTheObservedHgRule() {
        String a64 = "a".repeat(64);
        String b64 = "b".repeat(64);
        String h512 = "c".repeat(128);
        String[][] cases = {
            // {라벨, DIGEST 값, 받으면 true}
            {"strong plus short md5", "sha256:" + a64 + ",md5:aaaa", "true"},
            {"strong plus unknown algorithm", "sha256:" + a64 + ",foo:aa", "true"},
            {"strong plus odd-length sha1", "sha256:" + a64 + ",sha1:abc", "true"},
            {"identical duplicate", "sha256:" + a64 + ",sha256:" + a64, "true"},
            {"sha512 only", "sha512:" + h512, "true"},
            {"sha512 plus short md5", "sha512:" + h512 + ",md5:aaaa", "true"},
            {"alphanumeric names", "sha256:" + a64 + ",1foo:aa,foo1:bb", "true"},
            {"short sha256", "sha256:" + "a".repeat(63), "false"},
            {"short sha512 next to good sha256", "sha256:" + a64 + ",sha512:abc", "false"},
            {"non-hex md5", "sha256:" + a64 + ",md5:ZZ", "false"},
            {"upper-case hex", "sha256:" + a64.toUpperCase(Locale.ROOT), "false"},
            {"upper-case name", "sha256:" + a64 + ",Foo:aa", "false"},
            {"empty hex", "sha256:" + a64 + ",md5:", "false"},
            {"no colon", "sha256:" + a64 + ",foo", "false"},
            {"two colons", "sha256:" + a64 + ",foo:aa:bb", "false"},
            {"punctuation in name", "sha256:" + a64 + ",fo-o:aa", "false"},
            {"trailing comma", "sha256:" + a64 + ",", "false"},
            {"conflicting sha256", "sha256:" + a64 + ",sha256:" + b64, "false"},
            {"conflicting unknown name", "sha256:" + a64 + ",foo:aa,foo:bb", "false"},
            {"weak only", "md5:" + "a".repeat(32) + ",sha1:" + "a".repeat(40), "false"},
            {"unknown algorithm only", "foo:aa", "false"},
            {"empty value", "", "false"},
        };
        for (String[] c : cases) {
            String manifest = "http://h/x.hg BUNDLESPEC=gzip-v2 DIGEST=" + c[1] + "\n";
            assertThat(!CloneBundleStep.selectText(manifest, List.of()).isEmpty()).as(c[0]).isEqualTo(Boolean.parseBoolean(c[2]));
        }
    }
}
