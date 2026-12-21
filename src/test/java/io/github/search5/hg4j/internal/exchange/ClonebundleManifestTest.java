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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Verifies the clonebundles manifest format (S04 section 9, E-48). */
class ClonebundleManifestTest {
    private static List<ClonebundleManifest.Entry> parse(String s) {
        return ClonebundleManifest.parse(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void urlThenKeyValueFieldsSplitOnSpaceOrTab() {
        List<ClonebundleManifest.Entry> es = parse("https://x/a.hg BUNDLESPEC=gzip-v2\tREQUIRESNI=true  REQUIREDRAM=64MB\n");
        assertThat(es).hasSize(1);
        assertThat(es.get(0).url()).isEqualTo("https://x/a.hg");
        assertThat(es.get(0).attributes()).containsEntry("BUNDLESPEC", "gzip-v2").containsEntry("REQUIRESNI", "true")
                .containsEntry("REQUIREDRAM", "64MB");
    }

    @Test
    void percentDecodingOnKeysAndValuesPlusStaysAndFirstEqualsSplits() {
        ClonebundleManifest.Entry e = parse("http://x/b.hg a%2Bb=c+d%3De=f DIGEST=sha256:ab,sha1:cd BUNDLESPEC=zstd-v2%3Bcg.version%3D03\n").get(0);
        assertThat(e.attributes()).containsEntry("a+b", "c+d=e=f").containsEntry("DIGEST", "sha256:ab,sha1:cd")
                .containsEntry("BUNDLESPEC", "zstd-v2;cg.version=03");
    }

    @Test
    void laterDuplicateKeyWinsBlankLinesAndOtherKeysAreKept() {
        List<ClonebundleManifest.Entry> es = parse("\nhttp://a/1.hg heads=aa;bb bases=cc k=1 k=2\n\n  \nhttp://a/2.hg\n");
        assertThat(es).hasSize(2);
        assertThat(es.get(0).attributes()).containsEntry("k", "2").containsEntry("heads", "aa;bb").containsEntry("bases", "cc");
        assertThat(es.get(1).attributes()).isEmpty();
    }

    @Test
    void inlineBundlesAreNamedByThePeerBundleCacheScheme() {
        ClonebundleManifest.Entry e = parse("peer-bundle-cache://full.hg BUNDLESPEC=none-v2\nhttp://x/y.hg\n").get(0);
        assertThat(e.inlineName()).isEqualTo("full.hg");
        assertThat(parse("http://x/y.hg").get(0).inlineName()).isNull();
    }

    @Test
    void windowsLineEndingsAndFieldsWithoutEqualsAreTolerated() {
        List<ClonebundleManifest.Entry> es = parse("http://a/1.hg junk BUNDLESPEC=none-v2\r\n");
        assertThat(es.get(0).url()).isEqualTo("http://a/1.hg");
        assertThat(es.get(0).attributes()).containsEntry("BUNDLESPEC", "none-v2").doesNotContainKey("junk");
    }
}
