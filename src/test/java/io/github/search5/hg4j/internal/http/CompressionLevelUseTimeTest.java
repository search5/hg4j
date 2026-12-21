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
 * server.zliblevel, server.zstdlevel 의 범위와 형 오류는 그 압축 방식을 쓸 때만 실패한다(S03 5.2, S06 4.2; V09). 실제 hg 7.2 의 HTTP
 * 서버(2026-12-04)에서 관찰: {@code zliblevel=99} 이어도 {@code comp=zstd} 요청은 성공하고, 압축을 하지 않는 요청 종류도 없다(
 * 0.1 은 늘 zlib). 실패는 hg 가 응답 중간(200 뒤 본문 오류)에 하는 것과 달리 응답을 보내기 전의 500 이다.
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
     * 상대의 {@code comp=} 값 모양(읽기 규칙 빈틈 R3b1-17). 기대값은 실제 hg 7.2 의 HTTP 서버에 {@code X-HgProto-1} 헤더를 바꿔 보내 관찰한 것
     * (2026-12-04; 응답의 media type 과 방식 이름).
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

    /** S06 C-1: 설정한 수준이 실제로 적용된다(zlib 머리 둘째 바이트는 수준을 나타낸다: 0, 1 은 01, 6 은 9c, 9 는 da). */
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
