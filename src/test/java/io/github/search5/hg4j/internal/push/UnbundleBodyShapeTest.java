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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.luben.zstd.Zstd;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * R3b1-21: push 몸통의 머리와 압축 모양(S07 2절 2번, R-60, R-106). 정답은 실제 hg 7.2 의 HTTP {@code unbundle} 관찰이다(임시 서버에
 * 같은 몸통을 POST). 받아들여 개정이 늘었는지(APPLIED), 저장소가 그대로인지(UNCHANGED)를 비교한다. hg 가 파이썬 예외로 HTTP 500 을 낸 입력은
 * 변화가 없었다는 것만 정답이고 우리는 안전한 거절(변화 없음)이다.
 */
class UnbundleBodyShapeTest {
    private enum Outcome { APPLIED, UNCHANGED }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] deflate(byte[] data) {
        Deflater d = new Deflater();
        d.setInput(data);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (!d.finished()) {
            o.write(buf, 0, d.deflate(buf));
        }
        d.end();
        return o.toByteArray();
    }

    private static byte[] bundle(Path dir, Path src, String type) throws Exception {
        Path f = dir.resolve("b-" + type + ".hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "--base", "null", "--type", type, f.toString()).rc()).isZero();
        return Files.readAllBytes(f);
    }

    private static Map<String, Object[]> bundle1Variants(byte[] none, byte[] gz, byte[] bz) {
        byte[] cg = Arrays.copyOfRange(none, 6, none.length);
        Map<String, Object[]> v = new LinkedHashMap<>();
        v.put("empty", new Object[] {new byte[0], Outcome.UNCHANGED});
        v.put("3바이트", new Object[] {new byte[3], Outcome.UNCHANGED});
        v.put("HG1", new Object[] {ascii("HG1"), Outcome.UNCHANGED});
        v.put("HG10 만", new Object[] {ascii("HG10"), Outcome.UNCHANGED});
        v.put("HG10XX", new Object[] {cat(ascii("HG10XX"), cg), Outcome.UNCHANGED});
        v.put("소문자 hg10un", new Object[] {cat(ascii("hg10un"), cg), Outcome.UNCHANGED});
        v.put("HG30UN", new Object[] {cat(ascii("HG30UN"), cg), Outcome.UNCHANGED});
        v.put("HG10UN 머리만", new Object[] {ascii("HG10UN"), Outcome.UNCHANGED});
        v.put("머리 없는 changegroup(HTTP 도 받는다)", new Object[] {cg, Outcome.APPLIED});
        v.put("HG10UN 뒤 여분 바이트", new Object[] {cat(none, new byte[8], ascii("xx")), Outcome.APPLIED});
        v.put("gz 잘림", new Object[] {Arrays.copyOf(gz, gz.length / 2), Outcome.UNCHANGED});
        byte[] gzBad = gz.clone();
        gzBad[gz.length / 2] ^= (byte) 0xff;
        v.put("gz 깨짐", new Object[] {gzBad, Outcome.UNCHANGED});
        v.put("gz 뒤 여분 바이트", new Object[] {cat(gz, ascii("garbage")), Outcome.APPLIED});
        v.put("gz 머리만", new Object[] {ascii("HG10GZ"), Outcome.UNCHANGED});
        v.put("gz 스트림 둘", new Object[] {cat(ascii("HG10GZ"), deflate(Arrays.copyOf(cg, 20)),
                deflate(Arrays.copyOfRange(cg, 20, cg.length))), Outcome.UNCHANGED});
        v.put("bz 잘림", new Object[] {Arrays.copyOf(bz, bz.length / 2), Outcome.UNCHANGED});
        byte[] bzBad = bz.clone();
        bzBad[bz.length / 2] ^= (byte) 0xff;
        v.put("bz 깨짐", new Object[] {bzBad, Outcome.UNCHANGED});
        v.put("bz 뒤 여분 바이트", new Object[] {cat(bz, ascii("garbage")), Outcome.APPLIED});
        v.put("bz 머리만", new Object[] {ascii("HG10BZ"), Outcome.UNCHANGED});
        return v;
    }

    private static byte[] bundle2Raw(Path src, Path dir) throws Exception {
        byte[] cg;
        try (InputStream in = Files.newInputStream(dir.resolve("b-none-v2.hg"));
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            byte[] found = null;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    found = p.payload().readAllBytes();
                }
            }
            cg = found;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
            try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                po.write(cg);
            }
            w.finish();
        }
        byte[] all = out.toByteArray();
        int psz = ((all[4] & 0xff) << 24) | ((all[5] & 0xff) << 16) | ((all[6] & 0xff) << 8) | (all[7] & 0xff);
        return Arrays.copyOfRange(all, 8 + psz, all.length);
    }

    /** 사전(id 가 있는 서식 있는 사전)으로 압축한 프레임. */
    private static byte[] dictFrame(byte[] raw) {
        com.github.luben.zstd.ZstdDictTrainer t = new com.github.luben.zstd.ZstdDictTrainer(1 << 20, 4096);
        for (int i = 0; i < 400; i++) {
            t.addSample(ascii("sample " + i + " text for training a dictionary " + (i * 31) + " abcabcabc\n"));
        }
        byte[] dict = t.trainSamples();
        return Zstd.compressUsingDict(raw, dict, 3);
    }

    private static Map<String, Object[]> bundle2Variants(byte[] raw) {
        byte[] hz = cat(ascii("HG20"), new byte[] {0, 0, 0, 14}, ascii("Compression=ZS"));
        byte[] zs = Zstd.compress(raw);
        byte[] skip = cat(new byte[] {0x50, 0x2a, 0x4d, 0x18, 4, 0, 0, 0}, ascii("abcd"));
        Map<String, Object[]> v = new LinkedHashMap<>();
        v.put("zstd 정상", new Object[] {cat(hz, zs), Outcome.APPLIED});
        v.put("zstd 뒤 여분 바이트", new Object[] {cat(hz, zs, ascii("extra")), Outcome.APPLIED});
        v.put("zstd 스킵 프레임이 뒤", new Object[] {cat(hz, zs, skip), Outcome.APPLIED});
        v.put("zstd 스킵 프레임이 앞", new Object[] {cat(hz, skip, zs), Outcome.UNCHANGED});
        v.put("zstd 잘림", new Object[] {cat(hz, Arrays.copyOf(zs, zs.length - 6)), Outcome.UNCHANGED});
        v.put("zstd 프레임 둘", new Object[] {cat(hz, Zstd.compress(Arrays.copyOf(raw, raw.length / 2)),
                Zstd.compress(Arrays.copyOfRange(raw, raw.length / 2, raw.length))), Outcome.UNCHANGED});
        v.put("zstd 사전 id 가 있는 프레임(hg 는 파이썬 예외로 500, 변화 없음)", new Object[] {cat(hz, dictFrame(raw)), Outcome.UNCHANGED});
        v.put("모르는 Compression=XX", new Object[] {cat(ascii("HG20"), new byte[] {0, 0, 0, 14}, ascii("Compression=XX"), zs),
                Outcome.UNCHANGED});
        v.put("소문자 Compression=zs", new Object[] {cat(ascii("HG20"), new byte[] {0, 0, 0, 14}, ascii("Compression=zs"), zs),
                Outcome.UNCHANGED});
        v.put("gz 정상", new Object[] {cat(ascii("HG20"), new byte[] {0, 0, 0, 14}, ascii("Compression=GZ"), deflate(raw)), Outcome.APPLIED});
        v.put("gz 뒤 여분", new Object[] {cat(ascii("HG20"), new byte[] {0, 0, 0, 14}, ascii("Compression=GZ"), deflate(raw), ascii("xx")),
                Outcome.APPLIED});
        v.put("압축 없음 UN 뒤 여분", new Object[] {cat(ascii("HG20"), new byte[] {0, 0, 0, 14}, ascii("Compression=UN"), raw, ascii("trail")),
                Outcome.APPLIED});
        return v;
    }

    /** R3b1-35: obsmarkers 파트 내용이 틀려도 권고 파트는 읽고 버리고 계속하며, 필수 파트는 내용과 상관없이 전체를 거절한다(실제 hg 7.2 관찰). */
    private static Map<String, Object[]> obsmarkerVariants(Path dir) throws Exception {
        byte[] cg;
        try (InputStream in = Files.newInputStream(dir.resolve("b-none-v2.hg"));
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            byte[] found = null;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    found = p.payload().readAllBytes();
                }
            }
            cg = found;
        }
        Map<String, byte[]> payloads = new LinkedHashMap<>();
        payloads.put("junk", new byte[] {(byte) 0xff, (byte) 0xff, 'j', 'u', 'n', 'k'});
        payloads.put("ver9", new byte[] {9, 0, 0, 0});
        payloads.put("empty", new byte[0]);
        Map<String, Object[]> v = new LinkedHashMap<>();
        for (boolean mandatory : new boolean[] {false, true}) {
            for (var e : payloads.entrySet()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                    w.writePart("REPLYCAPS", List.of(), ascii("HG20\nchangegroup=01,02,03\nobsmarkers=V1"));
                    w.writePart(mandatory ? "OBSMARKERS" : "obsmarkers", List.of(), e.getValue());
                    try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                        po.write(cg);
                    }
                    w.finish();
                }
                v.put((mandatory ? "필수" : "권고") + " obsmarkers " + e.getKey(),
                        new Object[] {out.toByteArray(), mandatory ? Outcome.UNCHANGED : Outcome.APPLIED});
            }
        }
        return v;
    }

    @Test
    void bodyHeadersAndCompressionShapesFollowTheObservedHgHttpBehaviour() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("bodyshape-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("x"), "x\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
            byte[] none = bundle(dir, src, "none-v1");
            byte[] gz = bundle(dir, src, "gzip-v1");
            byte[] bz = bundle(dir, src, "bzip2-v1");
            bundle(dir, src, "none-v2");
            Map<String, Object[]> all = new LinkedHashMap<>(bundle1Variants(none, gz, bz));
            all.putAll(bundle2Variants(bundle2Raw(src, dir)));
            all.putAll(obsmarkerVariants(dir));
            Path base = dir.resolve("base");
            assertThat(TestHg.run(dir, "init", base.toString()).rc()).isZero();
            Files.writeString(base.resolve("a"), "a\n");
            assertThat(TestHg.run(base, "-R", base.toString(), "ci", "-qAm", "a", "-d", "1 0").rc()).isZero();
            int n = 0;
            for (var e : all.entrySet()) {
                Path dest = dir.resolve("dest" + n++);
                copyTree(base, dest);
                Outcome expected = (Outcome) e.getValue()[1];
                OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
                PushResponse r;
                try {
                    r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream((byte[]) e.getValue()[0])));
                } catch (java.io.IOException | RuntimeException ex) {
                    r = null; // 요청 전체의 실패도 변화 없음이면 안전한 거절이다
                }
                String revs = TestHg.run(dest, "-R", dest.toString(), "log", "-T", "{rev} ").out().trim();
                Outcome actual = revs.equals("0") ? Outcome.UNCHANGED : Outcome.APPLIED;
                assertThat(actual).as(e.getKey() + " (응답 " + (r == null ? "예외" : r.kind() + " rejected=" + r.rejected()) + ")").isEqualTo(expected);
                assertThat(TestHg.run(dest, "-R", dest.toString(), "verify", "-q").rc()).as(e.getKey() + " verify").isZero();
                if (expected == Outcome.UNCHANGED) {
                    assertThat(r == null || r.rejected()).as(e.getKey() + " 거절 응답").isTrue();
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /**
     * R3b1-32: 요청의 파트 수는 모든 종류의 합이고 정확히 100,000 개는 받고 100,001 개는 거절한다(우리 서버의 한도라 정답이 없다).
     * 몸통은 REPLYCAPS, 읽고 버리는 {@code output} 파트, CHANGEGROUP 한 개.
     */
    @Test
    void partCountLimitCountsEveryPartKindAndIsExclusiveOfTheLimit() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("partcount-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("x"), "x\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
            bundle(dir, src, "none-v2");
            byte[] cg;
            try (InputStream in = Files.newInputStream(dir.resolve("b-none-v2.hg"));
                    BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
                Part p;
                byte[] found = null;
                while ((p = r.nextPart()) != null) {
                    if (p.kind().equals("changegroup")) {
                        found = p.payload().readAllBytes();
                    }
                }
                cg = found;
            }
            for (int total : new int[] {100_000, 100_001}) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                    w.writePart("REPLYCAPS", List.of(), ascii("HG20\nchangegroup=01,02,03"));
                    for (int i = 0; i < total - 2; i++) {
                        w.writePart("output", List.of(), new byte[0]);
                    }
                    try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "02")))) {
                        po.write(cg);
                    }
                    w.finish();
                }
                Path dest = dir.resolve("dest" + total);
                assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
                OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
                PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray())));
                String revs = TestHg.run(dest, "-R", dest.toString(), "log", "-T", "{rev} ").out().trim();
                if (total == 100_000) {
                    assertThat(r.rejected()).as("한도값 정확히").isFalse();
                    assertThat(revs).isEqualTo("0");
                } else {
                    assertThat(r.rejected()).as("한도 초과").isTrue();
                    assertThat(revs).isEmpty();
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** R3b1-36: 거절 글이 255바이트를 넘으면 글자 경계에서 잘려 받는 쪽이 UTF-8 로 읽을 수 있다. */
    @Test
    void longRejectionMessageIsCutOnACharacterBoundary() {
        String korean = "가나다라마바사".repeat(20);
        String cut = PushResponses.cleanMessage(korean);
        assertThat(cut.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(255).isGreaterThan(252);
        assertThat(korean).startsWith(cut);
        String ascii255 = "a".repeat(255);
        assertThat(PushResponses.cleanMessage(ascii255)).isEqualTo(ascii255);
        assertThat(PushResponses.cleanMessage(ascii255 + "a")).isEqualTo(ascii255);
        String edge = "a".repeat(254) + "\u00e9"; // 256바이트: 둘째 바이트가 255째
        assertThat(PushResponses.cleanMessage(edge)).isEqualTo("a".repeat(254));
    }

    /**
     * R3b1-29: {@code .hg} 에 쓸 수 없는 저장소로 push 하면(실제 hg 는 HTTP 500) 아무것도 바뀌지 않고 거절이거나 입출력 오류다. 오류 글에
     * 서버 경로가 실리지 않는다(R-73).
     */
    @Test
    void readOnlyRepositoryRefusesTheBodyAndStaysUnchanged() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("rofs-");
        Path hgDir = null;
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("x"), "x\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
            byte[] none = bundle(dir, src, "none-v1");
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
            hgDir = dest.resolve(".hg");
            Assumptions.assumeTrue(hgDir.toFile().setWritable(false) && !Files.isWritable(hgDir), "권한을 막을 수 없다(root?)");
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            String text;
            try {
                PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(none)));
                assertThat(r.rejected()).isTrue();
                text = new String(r.bodyBytes(), StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                text = ""; // 입출력 오류는 전송 층(WireServer)이 fail 로 바꾸므로 메시지는 응답에 가지 않는다
            }
            hgDir.toFile().setWritable(true);
            assertThat(TestHg.run(dir, "-R", dest.toString(), "log", "-T", "{rev} ").out().trim()).isEmpty();
            assertThat(text).doesNotContain(dir.toString());
        } finally {
            if (hgDir != null) {
                hgDir.toFile().setWritable(true);
            }
            SafeFiles.deleteTree(dir);
        }
    }

    /**
     * R3b1-37: 남은 받기 임시 파일 정리는 이름꼴이 같은 것 가운데 일반 파일(잠기지 않은 것)만 지운다. 링크는 링크만 지우고 대상은 건드리지
     * 않으며, 폴더와 가리키는 곳이 없는 링크는 그대로 둔다.
     */
    @Test
    void staleSpoolCleanupNeverFollowsLinksOrRemovesFolders() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("spool-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("x"), "x\n");
            assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
            byte[] none = bundle(dir, src, "none-v1");
            Path dest = dir.resolve("dest");
            assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
            Path outside = dir.resolve("precious.txt");
            Files.writeString(outside, "keep\n");
            String prefix = io.github.search5.hg4j.internal.txn.Recovery.PUSH_SPOOL_PREFIX;
            Path link = dest.resolve(".hg/" + prefix + "link.tmp");
            Files.createSymbolicLink(link, outside);
            Path dangling = dest.resolve(".hg/" + prefix + "dangling.tmp");
            Files.createSymbolicLink(dangling, dir.resolve("nowhere"));
            Path folder = Files.createDirectory(dest.resolve(".hg/" + prefix + "folder.tmp"));
            Files.writeString(folder.resolve("inside"), "in\n");
            Path plain = dest.resolve(".hg/" + prefix + "plain.tmp");
            Files.writeString(plain, "stale\n");
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            assertThat(new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(none))).rejected()).isFalse();
            assertThat(Files.readString(outside)).isEqualTo("keep\n");
            assertThat(Files.exists(folder.resolve("inside"))).isTrue();
            assertThat(Files.isSymbolicLink(dangling)).isTrue();
            assertThat(Files.exists(plain)).as("잠기지 않은 일반 파일은 지운다").isFalse();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (var s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t);
                }
            }
        }
    }
}
