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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3-14(S04 10.4 마지막 항목, E-53~E-56; 위험 상): 받은 stream 의 항목 모양을 실제 hg 7.2 가 어떻게 읽는지 견준다.
 * 조작한 STREAM2 payload 를 bundle2 파일에 담아 빈 저장소에 {@code hg unbundle} 하면 hg 가 stream 을 적용한다(관찰). 같은 payload 를
 * 우리 받는 쪽({@code StreamStage.receiveV2})에 주어 받아들이는지 거절하는지를 비교한다. 우리가 hg 보다 엄격한 곳은 {@link #STRICTER}
 * 에 이유와 함께 적는다(원본보다 엄격 허용).
 */
class StreamEntryShapesHgTest {
    private static final String REQ = "generaldelta%2Crevlog-compression-zstd%2Crevlogv1%2Csparserevlog";

    private static void uvarint(ByteArrayOutputStream o, long v) {
        long x = v;
        while (x >= 0x80) {
            o.write((int) (x & 0x7f) | 0x80);
            x >>>= 7;
        }
        o.write((int) x);
    }

    private static void entry(ByteArrayOutputStream o, int kind, String name, byte[] data) {
        byte[] n = name.getBytes(StandardCharsets.ISO_8859_1);
        o.write(kind);
        uvarint(o, n.length);
        uvarint(o, data.length);
        o.writeBytes(n);
        o.writeBytes(data);
    }

    private record Case(byte[] payload, long bytecount, int filecount) {}

    private static final byte[] D4 = "AAAA".getBytes(StandardCharsets.ISO_8859_1);

    private static Case one(int kind, String name) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        entry(o, kind, name, D4);
        return new Case(o.toByteArray(), 4, 1);
    }

    private static Map<String, Case> cases(String dirForAbsolute) {
        Map<String, Case> m = new LinkedHashMap<>();
        m.put("ok-single", one('s', "data/a.i"));
        m.put("unknown-kind-x", one('x', "data/a.i"));
        m.put("kind-c", one('c', "data/a.i"));
        m.put("kind-zero-byte", one(0, "data/a.i"));
        m.put("name-empty", one('s', ""));
        ByteArrayOutputStream dup = new ByteArrayOutputStream();
        entry(dup, 's', "data/a.i", D4);
        entry(dup, 's', "data/a.i", D4);
        m.put("duplicate-name", new Case(dup.toByteArray(), 8, 2));
        ByteArrayOutputStream cs = new ByteArrayOutputStream();
        entry(cs, 's', "data/A.i", D4);
        entry(cs, 's', "data/a.i", D4);
        m.put("case-only-names", new Case(cs.toByteArray(), 8, 2));
        Case base = one('s', "data/a.i");
        m.put("bytecount-high", new Case(base.payload(), 5, 1));
        m.put("bytecount-low", new Case(base.payload(), 3, 1));
        m.put("filecount-high", new Case(base.payload(), 4, 2));
        m.put("filecount-low", new Case(base.payload(), 4, 0));
        ByteArrayOutputStream wide = new ByteArrayOutputStream();
        wide.write('s');
        for (int i = 0; i < 11; i++) {
            wide.write(0x81);
        }
        wide.write(1);
        wide.writeBytes(new byte[] {4});
        wide.writeBytes("data/a.iAAAA".getBytes(StandardCharsets.ISO_8859_1));
        m.put("uvarint-over-10-bytes", new Case(wide.toByteArray(), 4, 1));
        m.put("traversal", one('s', "../../../esc.i"));
        m.put("absolute", one('s', dirForAbsolute + "/abs.i"));
        m.put("nul-in-name", one('s', "data/a\0b.i"));
        m.put("dot-hg", one('s', ".hg/hgrc"));
        ByteArrayOutputStream trunc = new ByteArrayOutputStream();
        entry(trunc, 's', "data/a.i", D4);
        byte[] t = trunc.toByteArray();
        m.put("truncated-data", new Case(java.util.Arrays.copyOf(t, t.length - 2), 4, 1));
        ByteArrayOutputStream trail = new ByteArrayOutputStream();
        entry(trail, 's', "data/a.i", D4);
        trail.writeBytes(new byte[] {1, 2, 3});
        m.put("trailing-garbage", new Case(trail.toByteArray(), 4, 1));
        return m;
    }

    /** 우리가 hg 보다 엄격하거나 hg 가 예외로 죽는 모양과 이유(안전한 거절). */
    private static final Map<String, String> STRICTER = Map.ofEntries(
            Map.entry("name-empty", "표준판은 받고 Rust 판은 거절(두 판이 갈림): 이름 없는 항목은 저장소 파일이 될 수 없어 거절"),
            Map.entry("duplicate-name", "hg 는 같은 이름을 덮어쓰며 받음: 한 이름이 두 번이면 앞 내용이 사라져 거절"),
            Map.entry("bytecount-high", "hg 는 머리의 bytecount 를 검증하지 않음: 어긋난 합은 끊김이나 조작이라 거절(S04 10.4)"),
            Map.entry("bytecount-low", "hg 는 머리의 bytecount 를 검증하지 않음: 어긋난 합은 끊김이나 조작이라 거절(S04 10.4)"),
            Map.entry("filecount-low", "표준판은 받고 Rust 판은 거절: 개수가 어긋나면 거절(S04 10.4)"),
            Map.entry("traversal", "hg 는 .. 조각이 든 이름을 그대로 저장소 밖에 씀: 저장소 밖 쓰기 금지(S04 10.4)"),
            Map.entry("absolute", "hg 는 절대 경로 이름을 그대로 씀: 저장소 밖 쓰기 금지(S04 10.4)"),
            Map.entry("nul-in-name", "표준판은 받고 Rust 판은 거절: 이름의 NUL 은 거절"),
            Map.entry("dot-hg", "hg 는 .hg/hgrc 이름도 씀: 저장소 설정 덮어쓰기라 거절(S04 10.4)"),
            Map.entry("truncated-data", "hg 는 자료가 모자란 끝 항목도 받아 파일을 잘린 채 저장함(관찰, 데이터 손상이라 따르지 않음): 끊김은 거절"));

    private static byte[] bundle(Case c) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            try (OutputStream po = w.beginPart("STREAM2", java.util.List.of(PartParam.mandatory("bytecount", Long.toString(c.bytecount())),
                    PartParam.mandatory("filecount", Integer.toString(c.filecount())), PartParam.mandatory("requirements", REQ)))) {
                po.write(c.payload());
            }
            w.finish();
        }
        return out.toByteArray();
    }

    private static boolean hgAccepts(String hgBin, Path dir, String name, byte[] bundle) throws Exception {
        Path dest = dir.resolve("h-" + name);
        assertThat(TestHg.runWith(hgBin, dir, "init", dest.toString()).rc()).isZero();
        Path f = dir.resolve("b-" + name + ".hg");
        Files.write(f, bundle);
        return TestHg.runWith(hgBin, dir, "-R", dest.toString(), "unbundle", f.toString()).rc() == 0;
    }

    private static boolean oursAccepts(Path dir, String name, Case c) throws Exception {
        Path stage = dir.resolve("o-" + name);
        try (Watchdog wd = new Watchdog(0, 0, () -> false);
                StreamStage st = StreamStage.receiveV2(stage, Long.toString(c.bytecount()).getBytes(StandardCharsets.US_ASCII),
                        Integer.toString(c.filecount()).getBytes(StandardCharsets.US_ASCII), REQ.getBytes(StandardCharsets.US_ASCII),
                        new ByteArrayInputStream(c.payload()), wd)) {
            return st != null;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    @Test
    void entryShapesAreAcceptedOrRejectedLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("streamshape-");
        try {
            StringBuilder diffs = new StringBuilder();
            for (Map.Entry<String, Case> e : cases(dir.toString()).entrySet()) {
                byte[] b = bundle(e.getValue());
                boolean h = hgAccepts("/usr/bin/hg", dir, e.getKey(), b);
                boolean o = oursAccepts(dir, e.getKey(), e.getValue());
                String note = STRICTER.get(e.getKey());
                if (note != null) {
                    assertThat(o).as(e.getKey() + " (의도한 차이: " + note + ")").isFalse();
                    assertThat(h).as(e.getKey() + " hg").isTrue();
                } else if (o != h) {
                    diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
