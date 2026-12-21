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

/** Small rules of the remote transport layer: the own-capabilities text (R-41), filtering and ordering of clone bundles (R-85, R-87, R-88), JSON, and batch quoting. */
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
        String manifest = "http://h/a.hg BUNDLESPEC=xz-v2\n" // unknown compression
                + "ftp://h/b.hg BUNDLESPEC=gzip-v2\n" // unknown scheme
                + "largefile://abcdef BUNDLESPEC=gzip-v2\n" // not supported (R-87)
                + "file:///x.hg BUNDLESPEC=gzip-v2\n" // the remote may only name http and https URLs (R-31)
                + "http://h/s.hg BUNDLESPEC=none-v2%3Bstream%3Dv2\n" // stream bundles are not used (R-88)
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
                + "http://h/s3.hg BUNDLESPEC=none-streamv2\n" + "http://h/s4.hg BUNDLESPEC=gzip-v2%3Bstream%3Dv2\n" // compressed stream bundles are not used
                + "http://h/s5.hg BUNDLESPEC=none-packed1%3Brequirements%253Drevlogv1\n" // packed1 is set aside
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
     * S08 R-85e, DIGEST parsing (OBS-C3 re-observed, hg 7.2): an item is {@code name:hex}, the name is lowercase alphanumeric and the hex is at least one lowercase character.
     * Only sha256 (64) and sha512 (128) have their length checked; values for md5, sha1 and unknown names are not length-checked. A name that appears twice with different values
     * drops the line, and so does a list with neither sha256 nor sha512.
     */
    @Test
    void digestListFollowsTheObservedHgRule() {
        String a64 = "a".repeat(64);
        String b64 = "b".repeat(64);
        String h512 = "c".repeat(128);
        String[][] cases = {
            // {label, DIGEST value, true if accepted}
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
