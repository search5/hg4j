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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.exchange.WireCanon;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** S04 E-42: highest changegroup version common with the peer's {@code changegroup=} list. Expected values were observed from real hg 7.2 {@code serve --stdio}. */
class GaptWireRulesTest {
    private static final String TIP = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private static String hex(String s) {
        return HexFormat.of().formatHex(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void E42_getbundle_은_상대와_공통인_가장_높은_changegroup_판을_고른다() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            for (String[] row : new String[][] {{"01", "01"}, {"01%2C02", "02"}, {"01%2C02%2C03", "03"}, {"01%2C03", "03"}, {"03", "03"}}) {
                WireReplay.Got g = f.http("getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D" + row[0], "common",
                        "0".repeat(40), "heads", TIP);
                assertThat(g.kind()).isEqualTo("stream");
                assertThat(String.join("\n", WireCanon.bundle(g.data()))).as(row[0]).contains(hex("version") + " " + hex(row[1]));
            }
        }
    }
}
