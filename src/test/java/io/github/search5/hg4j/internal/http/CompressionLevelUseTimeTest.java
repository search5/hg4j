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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Range and type errors in {@code server.zliblevel} and {@code server.zstdlevel} fail only when that compression method is actually used (S03 5.2, S06 4.2; V09). Observed with the HTTP
 * server of a real hg 7.2: even with {@code zliblevel=99} a {@code comp=zstd} request succeeds, and there is no request type that skips compression (
 * protocol 0.1 always uses zlib). Unlike hg, which fails midway through the response (a body error after a 200), this library fails with a 500 before any response bytes are sent.
 */
class CompressionLevelUseTimeTest {
    private static final String NODE = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private static Fakes.Res get(String serverSection, String proto) throws Exception {
        try (ServerFixture fx = ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[server]\n" + serverSection + "\n")) {
            HgHttpServer s = HgHttpServer.builder(fx.hg, HgServerPolicy.defaults()).enforceWebPermissions(false).allowAnonymousPush(true).build();
            Fakes.Req req = new Fakes.Req("GET", "/", "cmd=getbundle&heads=" + NODE + "&common=" + "0".repeat(40) + "&bundlecaps=HG20")
                    .header("X-HgProto-1", proto);
            Fakes.Res res = new Fakes.Res();
            s.service(req.proxy(), res.proxy());
            return res;
        }
    }

    private static String type(Fakes.Res r) {
        return r.headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Content-Type")).map(java.util.Map.Entry::getValue)
                .findFirst().orElse("");
    }

    @Test
    void anOutOfRangeZlibLevelFailsOnlyWhenZlibIsUsed() throws Exception {
        for (String bad : new String[] {"zliblevel=99", "zliblevel=-2", "zliblevel=10", "zliblevel=abc"}) {
            Fakes.Res zstd = get(bad, "0.1 0.2 comp=zstd");
            assertThat(zstd.status).as(bad + " comp=zstd").isEqualTo(200);
            assertThat(type(zstd)).isEqualTo("application/mercurial-0.2");
            assertThat(new String(zstd.body.toByteArray(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("\u0004zstd");
            Fakes.Res z = get(bad, "0.1 0.2 comp=zlib");
            assertThat(z.status).as(bad + " comp=zlib " + type(z) + " " + new String(z.body.toByteArray(), StandardCharsets.ISO_8859_1)).isEqualTo(500);
            assertThat(get(bad, "0.1").status).as(bad + " 0.1 은 늘 zlib").isEqualTo(500);
            assertThat(get(bad, "0.1 0.2 comp=none").status).as(bad + " none 은 서버 목록에 없어 0.1 zlib").isEqualTo(500);
        }
        for (String ok : new String[] {"zliblevel=-1", "zliblevel=0", "zliblevel=9"}) {
            assertThat(get(ok, "0.1 0.2 comp=zlib").status).as(ok).isEqualTo(200);
        }
    }

    @Test
    void anOutOfRangeZstdLevelFailsOnlyWhenZstdIsUsed() throws Exception {
        for (String bad : new String[] {"zstdlevel=99", "zstdlevel=23", "zstdlevel=abc"}) {
            assertThat(get(bad, "0.1 0.2 comp=zstd").status).as(bad + " comp=zstd").isEqualTo(500);
            for (String proto : new String[] {"0.1 0.2 comp=zlib", "0.1", "0.1 0.2 comp=none"}) {
                Fakes.Res r = get(bad, proto);
                assertThat(r.status).as(bad + " " + proto).isEqualTo(200);
                assertThat(r.body.toByteArray()).isNotEmpty();
            }
        }
        for (String ok : new String[] {"zstdlevel=22", "zstdlevel=0", "zstdlevel=-5"}) {
            assertThat(get(ok, "0.1 0.2 comp=zstd").status).as(ok).isEqualTo(200);
        }
    }


    /**
     * Shapes of the peer's {@code comp=} value (reader-rule gap R3b1-17). The expected values were observed by sending varied {@code X-HgProto-1} headers to the HTTP server of a real hg 7.2
     * (the response media type and the compression method name).
     */
    @Test
    void thePeerCompressionListIsReadLikeHg() throws Exception {
        String[][] table = {
                {"0.1 0.2 comp=zlib", "0.2", "zlib"}, {"0.1 0.2 comp=ZLIB", "0.1", "zlib"}, {"0.1 0.2 comp=zstd,zlib", "0.2", "zstd"},
                {"0.2 comp=zlib,,none", "0.2", "zlib"}, {"0.2 comp=none,zlib", "0.2", "zlib"}, {"0.2 comp= zlib", "0.1", "zlib"},
                {"0.2 comp=zstd comp=zlib", "0.2", "zstd"}, {"0.2 comp=zlib,zlib", "0.2", "zlib"}, {"0.2 comp=zstd, zlib", "0.2", "zstd"},
                {"0.2 comp=bzip2,zlib", "0.2", "zlib"}, {"0.2  comp=zlib", "0.2", "zlib"}, {"0.2 comp=zlib ", "0.2", "zlib"},
                {"0.2 COMP=zstd", "0.2", "zlib"}, {"0.2 comp=zlib;q", "0.1", "zlib"}, {"0.2 comp=Zstd,zlib", "0.2", "zlib"}};
        for (String[] row : table) {
            Fakes.Res r = get("", row[0]);
            assertThat(r.status).as(row[0]).isEqualTo(200);
            assertThat(type(r)).as(row[0]).isEqualTo("application/mercurial-" + row[1]);
            byte[] b = r.body.toByteArray();
            if (row[1].equals("0.2")) {
                assertThat(new String(b, 1, b[0], StandardCharsets.ISO_8859_1)).as(row[0]).isEqualTo(row[2]);
            } else {
                assertThat(b[0]).as(row[0] + " zlib 머리").isEqualTo((byte) 0x78);
            }
        }
    }

    /** S06 C-1: the configured level is actually applied (the second byte of the zlib header encodes the level: level 0 or 1 gives 01, 6 gives 9c, 9 gives da). */
    @Test
    void theConfiguredZlibLevelIsApplied() throws Exception {
        int stored = 0;
        int best = 0;
        for (String[] row : new String[][] {{"zliblevel=0", "01"}, {"zliblevel=1", "01"}, {"zliblevel=6", "9c"}, {"zliblevel=9", "da"}}) {
            byte[] b = get(row[0], "0.1").body.toByteArray();
            assertThat(java.util.HexFormat.of().formatHex(b, 0, 2)).as(row[0]).isEqualTo("78" + row[1]);
            if (row[0].endsWith("=0")) {
                stored = b.length;
            } else if (row[0].endsWith("=9")) {
                best = b.length;
            }
        }
        assertThat(stored).isGreaterThan(best);
    }
}
