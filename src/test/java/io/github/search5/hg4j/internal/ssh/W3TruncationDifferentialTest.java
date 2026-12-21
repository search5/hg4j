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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 잘린 몸통의 글을 실제 hg 7.2 와 같은 입력으로 견준다: 압축한 판 01(GZ, BZ), bundle2 안의 판 02 changegroup, 파일 {@code unbundle}.
 */
class W3TruncationDifferentialTest {
    private static final Pattern TEXT = Pattern.compile("(stream ended unexpectedly \\(got \\d+ bytes, expected \\d+\\)|invalid chunk length -?\\d+)");

    private static String text(String s) {
        Matcher m = TEXT.matcher(s);
        return m.find() ? m.group(1) : "(없음) " + s.replaceAll("[^\\x20-\\x7e]", ".");
    }

    private static void run(Path repo, String... a) throws Exception {
        List<String> args = new ArrayList<>(List.of("-R", repo.toString()));
        args.addAll(List.of(a));
        TestHg.Out o = TestHg.run(repo, args.toArray(String[]::new));
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static Path source(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        byte[] noise = new byte[3000];
        new Random(7).nextBytes(noise);
        for (int i = 1; i <= 3; i++) {
            Files.write(src.resolve("f" + i), noise);
            run(src, "ci", "-qAm", "c" + i, "-u", "t", "-d", i + " 0");
        }
        return src;
    }

    private static byte[] bundle(Path src, Path dir, String type) throws Exception {
        Path b = dir.resolve(type + ".hg");
        run(src, "bundle", "-q", "-a", "-t", type, b.toString());
        return Files.readAllBytes(b);
    }

    private static Path empty(Path dir, String name) throws Exception {
        Path r = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", r.toString()).rc()).isZero();
        return r;
    }

    private static byte[] frame(byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(("unbundle\nheads 10\n666f726365" + body.length + "\n").getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(body);
        o.writeBytes("0\n".getBytes(StandardCharsets.US_ASCII));
        return o.toByteArray();
    }

    /** 표준 출력과 오류 채널을 이은 글. */
    private static String real(Path repo, byte[] input) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg -R \"$0\" serve --stdio", repo.toString());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().write(input);
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        p.waitFor(60, TimeUnit.SECONDS);
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    private static String ours(Path repo, byte[] input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(input), out, err, false);
        }
        return out.toString(StandardCharsets.ISO_8859_1) + err.toString(StandardCharsets.UTF_8);
    }

    /** 머리 뒤의 첫 파트(changegroup)의 머리와 내용. */
    private static byte[][] changegroupPart(byte[] b) {
        ByteBuffer in = ByteBuffer.wrap(b, 4, b.length - 4);
        int params = in.getInt();
        in.position(in.position() + params);
        byte[] header = new byte[in.getInt()];
        in.get(header);
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        int len;
        while ((len = in.getInt()) != 0) {
            byte[] x = new byte[len];
            in.get(x);
            payload.writeBytes(x);
        }
        return new byte[][] {header, payload.toByteArray()};
    }

    private static byte[] bundle2(byte[] header, byte[] payload) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes("HG20\0\0\0\0".getBytes(StandardCharsets.US_ASCII));
        o.writeBytes(ByteBuffer.allocate(4).putInt(header.length).array());
        o.writeBytes(header);
        if (payload.length > 0) {
            o.writeBytes(ByteBuffer.allocate(4).putInt(payload.length).array());
            o.writeBytes(payload);
        }
        o.writeBytes(new byte[8]);
        return o.toByteArray();
    }

    private static List<Integer> cuts(int length) {
        List<Integer> c = new ArrayList<>();
        for (int at : new int[] {0, 2, 4, 30, 84, 100, 104, 130, length / 3, length / 2, length * 3 / 4, length - 9, length - 5, length - 2}) {
            if (at >= 0 && at < length && !c.contains(at)) {
                c.add(at);
            }
        }
        return c;
    }

    @Test
    void truncatedBodiesSayTheSameNumbersAsHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3trunc");
        try {
            Path src = source(dir);
            Path a = empty(dir, "real");
            Path b = empty(dir, "ours");
            List<String> diffs = new ArrayList<>();
            for (String type : new String[] {"gzip-v1", "bzip2-v1"}) {
                byte[] file = bundle(src, dir, type);
                for (int cut : cuts(file.length - 6)) {
                    byte[] body = Arrays.copyOf(file, cut + 6);
                    String real = real(a, frame(body));
                    String mine = ours(b, frame(body));
                    if (real.contains("added ")) {
                        // 끝 표시 뒤의 압축 꼬리만 잘린 것: hg 는 받고 우리는 거절한다(S04 E-78, D-7 확정). hg 쪽 저장소는 새로 만든다
                        assertThat(mine).contains("abort: stream ended unexpectedly");
                        a = empty(dir, "real-" + type + cut);
                        continue;
                    }
                    String x = text(real);
                    String y = text(mine);
                    if (!x.equals(y)) {
                        diffs.add(type + " " + cut + ": hg " + x + " / 우리 " + y);
                    }
                }
            }
            byte[][] part = changegroupPart(bundle(src, dir, "none-v2"));
            for (int cut : cuts(part[1].length)) {
                byte[] body = bundle2(part[0], Arrays.copyOf(part[1], cut));
                String x = text(real(a, frame(body)));
                String y = text(ours(b, frame(body)));
                if (!x.equals(y)) {
                    diffs.add("bundle2 cg02 " + cut + ": hg " + x + " / 우리 " + y);
                }
            }
            Path three = dir.resolve("cg03.hg");
            run(src, "bundle", "-q", "-a", "-t", "none-v2;cg.version=03", three.toString());
            byte[][] part3 = changegroupPart(Files.readAllBytes(three));
            assertThat(new String(part3[0], StandardCharsets.ISO_8859_1)).contains("version03");
            for (int cut : cuts(part3[1].length)) {
                byte[] body = bundle2(part3[0], Arrays.copyOf(part3[1], cut));
                String x = text(real(a, frame(body)));
                String y = text(ours(b, frame(body)));
                if (!x.equals(y)) {
                    diffs.add("bundle2 cg03 " + cut + ": hg " + x + " / 우리 " + y);
                }
            }
            byte[] one = bundle(src, dir, "none-v1");
            AddressPolicy local = AddressPolicy.builder().allowLocalSources(true).build();
            for (int cut : cuts(one.length - 6)) {
                Path f = Files.write(dir.resolve("cut.hg"), Arrays.copyOf(one, cut + 6));
                TestHg.Out o = TestHg.run(a, "-R", a.toString(), "unbundle", f.toString());
                String y;
                try (Hg hg = Hg.open(b, OpenOptions.defaults().environment(HgEnvironment.builder().addressPolicy(local).build()))) {
                    hg.unbundle().setSource(f).call();
                    y = "(성공)";
                } catch (HgException e) {
                    y = text(String.valueOf(e.getMessage()));
                }
                if (!text(o.out()).equals(y)) {
                    diffs.add("파일 unbundle " + cut + ": hg " + text(o.out()) + " / 우리 " + y);
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** hg 가 비정상 종료하는 몸통(압축이 아닌 자료, delta 머리보다 짧은 조각)은 저장소를 바꾸지 않고 한 줄로 거절한다. */
    @Test
    void bodiesThatCrashHgAreRefusedCleanly() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3junk");
        try {
            Path b = empty(dir, "ours");
            for (String body : new String[] {"HG10GZjunkjunk", "HG10BZjunk", "HG10UN\0\0\0\u0010" + "x".repeat(200)}) {
                String all = ours(b, frame(body.getBytes(StandardCharsets.ISO_8859_1)));
                assertThat(all.split("abort: ", -1)).as(body).hasSize(2);
                assertThat(all).doesNotContain("Exception").doesNotContain(b.toString());
                assertThat(Files.exists(b.resolve(".hg/store/00changelog.i"))).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
