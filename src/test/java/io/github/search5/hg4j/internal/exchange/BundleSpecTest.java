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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import java.io.IOException;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Verifies bundlespec parsing (S04 8.1): the accepted forms and the exact rejection messages. Expected values are written inline in this file. */
class BundleSpecTest {
    private static String spec(String requested, boolean generalDelta) throws IOException {
        return BundleSpec.parse(requested, generalDelta).describe("");
    }

    @Test
    void defaultsFollowGeneraldelta() throws IOException {
        assertThat(spec("", false)).isEqualTo("bzip2-v1");
        assertThat(spec("", true)).isEqualTo("bzip2-v2");
        for (String c : new String[] {"none", "gzip", "bzip2"}) {
            assertThat(spec(c, false)).isEqualTo(c + "-v1");
            assertThat(spec(c, true)).isEqualTo(c + "-v2");
        }
        assertThat(spec("zstd", false)).isEqualTo("zstd-v2");
        assertThat(spec("zstd", true)).isEqualTo("zstd-v2");
    }

    @Test
    void typeOnlyRequestsUseBzip2() throws IOException {
        assertThat(spec("v1", true)).isEqualTo("bzip2-v1");
        assertThat(spec("v2", false)).isEqualTo("bzip2-v2");
        assertThat(spec("v3", true)).isEqualTo("bzip2-v2;cg.version=03");
        assertThat(spec("bundle2", false)).isEqualTo("bzip2-v2");
        assertThat(spec("none-bundle2", true)).isEqualTo("none-v2");
        assertThat(spec("none-v3", true)).isEqualTo("none-v2;cg.version=03");
        assertThat(spec("bzip2-v3", true)).isEqualTo("bzip2-v2;cg.version=03");
    }

    @Test
    void keysAndCaseAndUnknownKeys() throws IOException {
        assertThat(spec("NONE-v2", true)).isEqualTo("none-v2");
        assertThat(spec("none-v2;unknown=1", true)).isEqualTo("none-v2");
        BundleSpec s = BundleSpec.parse("v2;phases=yes", true);
        assertThat(s.phases()).isTrue();
        assertThat(BundleSpec.parse("v3", true).phases()).isTrue();
        assertThat(BundleSpec.parse("v2", true).phases()).isFalse();
        BundleSpec nocg = BundleSpec.parse("none-v2;changegroup=false;phases=true", true);
        assertThat(nocg.changegroup()).isFalse();
        BundleSpec nocache = BundleSpec.parse("none-v2;revbranchcache=false;tagsfnodescache=false", true);
        assertThat(nocache.revbranchcache()).isFalse();
        assertThat(nocache.tagsfnodescache()).isFalse();
        assertThat(BundleSpec.parse("none-v2;cg.version=01", true).bundle1()).isTrue();
        assertThat(spec("none-v2;cg.version=03", true)).isEqualTo("none-v2;cg.version=03");
        assertThat(BundleSpec.parse("none-v2;cg.version=03", true).phases()).isFalse();
        assertThat(BundleSpec.parse("gzip-v2", true).compression()).isEqualTo(Compression.GZIP);
    }

    @Test
    void streamSpecs() throws IOException {
        BundleSpec s = BundleSpec.parse("streamv2", false);
        assertThat(s.stream()).isTrue();
        assertThat(s.describe("revlogv1")).isEqualTo("none-v2;stream=v2;requirements%3Drevlogv1");
        assertThat(BundleSpec.parse("none-v2;stream=v2", true).stream()).isTrue();
    }

    @Test
    void rejectionsUseTheSpecifiedMessages() throws IOException {
        assertThatThrownBy(() -> BundleSpec.parse("zstd-v1", true)).isInstanceOf(BundleSpecException.class)
                .hasMessage("compression engine zstd is not supported on v1 bundles");
        assertThatThrownBy(() -> BundleSpec.parse("foo", true)).hasMessage("foo is not a recognized bundle specification");
        assertThatThrownBy(() -> BundleSpec.parse("foo-v2", true)).hasMessage("foo compression is not supported");
        assertThatThrownBy(() -> BundleSpec.parse("none-v9", true)).hasMessage("v9 is not a recognized bundle version");
        assertThatThrownBy(() -> BundleSpec.parse("none-packed1", true))
                .hasMessage("packed bundles cannot be produced by \"hg bundle\"");
        assertThatThrownBy(() -> BundleSpec.parse("packed1", true))
                .hasMessage("packed bundles cannot be produced by \"hg bundle\"");
        assertThatThrownBy(() -> BundleSpec.parse("none-v2;cg.version=05", true))
                .hasMessage("repository does not support bundle version 05");
        assertThatThrownBy(() -> BundleSpec.parse("none-v2;cg.version=04", true))
                .hasMessage("repository does not support bundle version 04");
        // Malformed key=value parameters are rejected with a {@code BundleSpecException} (D-1)
        assertThatThrownBy(() -> BundleSpec.parse("none-v2;phases", true)).isInstanceOf(BundleSpecException.class);
        assertThatThrownBy(() -> BundleSpec.parse("none-v2;phases=maybe", true)).isInstanceOf(BundleSpecException.class);
        // Obsolescence markers are not exchanged, so requesting them is rejected
        assertThatThrownBy(() -> BundleSpec.parse("none-v2;obsolescence=true", true))
                .isInstanceOf(BundleSpecException.class);
        assertThat(BundleSpec.parse("none-v2;obsolescence=false", true).obsolescence()).isFalse();
    }

    @Test
    void lfsRepositoriesCannotUseVersion01AndVersion02IsRaisedTo03() throws IOException {
        Set<String> lfs = Set.of("revlogv1", "generaldelta", "lfs");
        assertThatThrownBy(() -> BundleSpec.parse("none-v1", true).forRepository(lfs))
                .hasMessage("repository does not support bundle version 01");
        assertThat(BundleSpec.parse("none-v2", true).forRepository(lfs).describe("")).isEqualTo("none-v2;cg.version=03");
        assertThat(BundleSpec.parse("none-v3", true).forRepository(lfs).describe("")).isEqualTo("none-v2;cg.version=03");
        assertThat(BundleSpec.parse("none-v1", true).forRepository(Set.of("revlogv1")).describe("")).isEqualTo("none-v1");
    }
}
