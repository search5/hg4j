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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.RemoteFixtures;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** HTTP 의 {@code unbundle} 답을 실제 {@code hg serve} 와 견준다: 잘리거나 손상된 판 01 몸통(압축 포함), bundle2 파트의 순서, 훅 출력이 있는 bundle2 의 파트(S07 R-71a). */
class W3HttpDifferentialTest {
    private static Path repo(Path dir, String name, String hgrc) throws Exception {
        Path r = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", r.toString()).rc()).isZero();
        Files.writeString(r.resolve(".hg/hgrc"), "[web]\nallow_push = *\npush_ssl = False\n" + hgrc);
        return r;
    }

    private static RawHttp.Response post(int port, byte[] body) throws Exception {
        return RawHttp.send(port, "POST", "/?cmd=unbundle&heads=666f726365",
                List.<String[]>of(new String[] {"Content-Type", "application/mercurial-0.1"}), body);
    }

    private static RawHttp.Response ours(Path repo, byte[] body) throws Exception {
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
            Fakes.Res res = new Fakes.Res();
            Fakes.Req req = new Fakes.Req("POST", "/", "cmd=unbundle&heads=666f726365").header("Content-Type", "application/mercurial-0.1")
                    .header("Content-Length", String.valueOf(body.length)).body(body);
            req.remoteUser = "alice";
            s.service(req.proxy(), res.proxy());
            return new RawHttp.Response(res.status, java.util.Map.of(), res.body.toByteArray(), false);
        }
    }

    /** bundle2 답의 파트: {@code 종류[in-reply-to] 내용}. 이어지는 output 은 합친다. 압축 협상 머리는 없다. */
    private static List<String> parts(byte[] b) {
        ByteBuffer in = ByteBuffer.wrap(b);
        byte[] magic = new byte[4];
        in.get(magic);
        assertThat(new String(magic, StandardCharsets.US_ASCII)).isEqualTo("HG20");
        int params = in.getInt();
        in.position(in.position() + params);
        List<String> out = new ArrayList<>();
        int len;
        while ((len = in.getInt()) != 0) {
            byte[] h = new byte[len];
            in.get(h);
            String type = new String(h, 1, h[0], StandardCharsets.US_ASCII);
            int p = 1 + h[0] + 4;
            int count = (h[p] & 0xff) + (h[p + 1] & 0xff);
            p += 2;
            int data = p + 2 * count;
            StringBuilder args = new StringBuilder();
            for (int i = 0; i < count; i++) {
                int k = h[p + 2 * i] & 0xff;
                int v = h[p + 2 * i + 1] & 0xff;
                args.append(' ').append(new String(h, data, k, StandardCharsets.ISO_8859_1)).append('=')
                        .append(new String(h, data + k, v, StandardCharsets.ISO_8859_1));
                data += k + v;
            }
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            int n;
            while ((n = in.getInt()) != 0) {
                byte[] x = new byte[n];
                in.get(x);
                payload.writeBytes(x);
            }
            String head = type.toLowerCase(java.util.Locale.ROOT) + args + " | ";
            String text = payload.toString(StandardCharsets.UTF_8);
            if (type.equalsIgnoreCase("output") && !out.isEmpty() && out.get(out.size() - 1).startsWith(head)) {
                out.set(out.size() - 1, out.get(out.size() - 1) + text);
            } else {
                out.add(head + text);
            }
        }
        return out;
    }

    private static Path source(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        Files.writeString(src.resolve("f"), "a\n");
        assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "c1", "-u", "t", "-d", "1 0").rc()).isZero();
        return src;
    }

    private static byte[] bundle(Path src, Path dir, String type) throws Exception {
        Path b = dir.resolve(type + ".hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "-a", "-t", type, b.toString()).rc()).isZero();
        return Files.readAllBytes(b);
    }

    @Test
    void truncatedBundle1BodiesAnswerAsHgServeDoes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3http1");
        try {
            byte[] one = bundle(source(dir), dir, "none-v1");
            Path a = repo(dir, "real", "");
            Path b = repo(dir, "ours", "");
            List<String> diffs = new ArrayList<>();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, a, List.of())) {
                for (int cut : new int[] {6, 8, 20, one.length / 2, one.length - 2}) {
                    byte[] body = Arrays.copyOf(one, cut);
                    RawHttp.Response x = post(serve.port, body);
                    RawHttp.Response y = ours(b, body);
                    // S07 R-73a: 잘린 판 01 몸통의 답은 hg 처럼 출력까지만이며 사유 줄이 없다
                    if (x.status() != y.status() || !y.text().equals(x.text())) {
                        diffs.add(cut + ": hg " + x.status() + " " + x.text().replace("\n", "\\n") + " / 우리 " + y.status() + " "
                                + y.text().replace("\n", "\\n"));
                    }
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** 압축한 판 01(GZ, BZ) 몸통이 잘렸을 때의 HTTP 답. 끝 표시 뒤의 압축 꼬리만 잘린 것은 S04 E-78 의 의도적 차이라 뺀다. */
    @Test
    void truncatedCompressedBundle1BodiesAnswerAsHgServeDoes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3httpz");
        try {
            Path src = source(dir);
            Path a = repo(dir, "real", "");
            Path b = repo(dir, "ours", "");
            List<String> diffs = new ArrayList<>();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, a, List.of())) {
                for (String type : new String[] {"gzip-v1", "bzip2-v1"}) {
                    byte[] one = bundle(src, dir, type);
                    for (int cut : new int[] {6, 8, 20, one.length / 2}) {
                        byte[] body = Arrays.copyOf(one, cut);
                        RawHttp.Response x = post(serve.port, body);
                        RawHttp.Response y = ours(b, body);
                        if (x.status() != y.status() || !y.text().equals(x.text())) {
                            diffs.add(type + " " + cut + ": hg " + x.status() + " " + x.text().replace("\n", "\\n") + " / 우리 " + y.status() + " "
                                    + y.text().replace("\n", "\\n"));
                        }
                    }
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** 압축 자료 자체가 손상된 판 01 몸통(11506). 흐름 머리, 가운데, 검사합을 한 바이트씩 뒤집는다. */
    @Test
    void corruptedCompressedBundle1BodiesAnswerAsHgServeDoes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3httpc");
        try {
            Path src = source(dir);
            Path a = repo(dir, "real", "");
            Path b = repo(dir, "ours", "");
            List<String> diffs = new ArrayList<>();
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, a, List.of())) {
                for (String type : new String[] {"gzip-v1", "bzip2-v1"}) {
                    byte[] one = bundle(src, dir, type);
                    for (int at : new int[] {6, 8, 12, one.length / 2, one.length - 6, one.length - 1}) {
                        byte[] body = one.clone();
                        body[at] ^= 0x55;
                        RawHttp.Response x = post(serve.port, body);
                        RawHttp.Response y = ours(b, body);
                        // 압축 해제가 실패하면 hg 는 500 으로 죽는다(hg 의 버그, 따르지 않음). 우리는 변경 없는 거절 답이다(S07 R-73a)
                        boolean cleanRefusal = x.status() == 500 && y.status() == 200 && y.text().startsWith("0\n");
                        if (!cleanRefusal && (x.status() != y.status() || !y.text().equals(x.text()))) {
                            diffs.add(type + " @" + at + "/" + one.length + ": hg " + x.status() + " " + x.text().replace("\n", "\\n")
                                    + " / 우리 " + y.status() + " " + y.text().replace("\n", "\\n"));
                        }
                    }
                }
                assertThat(TestHg.run(a, "-R", a.toString(), "verify", "-q").rc()).isZero();
            }
            assertThat(TestHg.run(b, "-R", b.toString(), "verify", "-q").rc()).isZero();
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static byte[] part(String type, List<String[]> mandatory, byte[] payload, int id) {
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write(type.length());
        h.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
        h.writeBytes(ByteBuffer.allocate(4).putInt(id).array());
        h.write(mandatory.size());
        h.write(0);
        for (String[] kv : mandatory) {
            h.write(kv[0].length());
            h.write(kv[1].length());
        }
        for (String[] kv : mandatory) {
            h.writeBytes(kv[0].getBytes(StandardCharsets.US_ASCII));
            h.writeBytes(kv[1].getBytes(StandardCharsets.US_ASCII));
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(ByteBuffer.allocate(4).putInt(h.size()).array());
        o.writeBytes(h.toByteArray());
        if (payload.length > 0) {
            o.writeBytes(ByteBuffer.allocate(4).putInt(payload.length).array());
            o.writeBytes(payload);
        }
        o.writeBytes(new byte[4]);
        return o.toByteArray();
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes("HG20\0\0\0\0".getBytes(StandardCharsets.US_ASCII));
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        o.writeBytes(new byte[4]);
        return o.toByteArray();
    }

    /** {@code check:bookmarks}, {@code phase-heads}, {@code pushkey} 파트의 순서를 바꾼 요청: 응답 파트(in-reply-to 포함)와 훅 환경이 hg 와 같다. */
    @Test
    void pushkeyHookOutputPartsAndEnvironmentMatchHgForMixedPartOrders() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3httppk");
        try {
            Path src = source(dir);
            String node = TestHg.run(src, "-R", src.toString(), "log", "-r", "0", "-T", "{node}").out().trim();
            byte[] raw = java.util.HexFormat.of().parseHex(node);
            byte[] caps = part("REPLYCAPS", List.of(), "HG20\nerror=abort,pushkey\npushkey".getBytes(StandardCharsets.US_ASCII), 0);
            byte[] ff = new byte[20];
            Arrays.fill(ff, (byte) 0xff);
            ByteArrayOutputStream cb = new ByteArrayOutputStream();
            cb.writeBytes(ff);
            cb.writeBytes(new byte[] {0, 2, 'm', 'k'});
            ByteArrayOutputStream ph = new ByteArrayOutputStream();
            ph.writeBytes(ByteBuffer.allocate(4).putInt(0).array());
            ph.writeBytes(raw);
            byte[] checkBookmarks = part("CHECK:BOOKMARKS", List.of(), cb.toByteArray(), 1);
            byte[] phaseHeads = part("PHASE-HEADS", List.of(), ph.toByteArray(), 2);
            byte[] pushkey = part("PUSHKEY", List.<String[]>of(new String[] {"namespace", "bookmarks"}, new String[] {"key", "mk"},
                    new String[] {"old", ""}, new String[] {"new", node}), new byte[0], 3);
            java.util.Map<String, byte[]> bodies = new java.util.LinkedHashMap<>();
            bodies.put("check-phase-key", join(caps, checkBookmarks, phaseHeads, pushkey));
            bodies.put("check-key-phase", join(caps, checkBookmarks, pushkey, phaseHeads));
            bodies.put("phase-check-key", join(caps, phaseHeads, checkBookmarks, pushkey));
            bodies.put("key-phase", join(caps, pushkey, phaseHeads));
            byte[] phaseKey = part("PUSHKEY", List.<String[]>of(new String[] {"namespace", "phases"}, new String[] {"key", node},
                    new String[] {"old", "1"}, new String[] {"new", "0"}), new byte[0], 4);
            bodies.put("phasekey-key", join(caps, phaseKey, pushkey));
            bodies.put("phase-phasekey-key", join(caps, phaseHeads, phaseKey, pushkey));
            List<String> diffs = new ArrayList<>();
            int n = 0;
            for (String exit : new String[] {"", "; exit 1"}) {
                for (java.util.Map.Entry<String, byte[]> e : bodies.entrySet()) {
                    Path[] repos = new Path[2];
                    Path[] logs = new Path[2];
                    for (int i = 0; i < 2; i++) {
                        repos[i] = dir.resolve("r" + n + "-" + i);
                        logs[i] = dir.resolve("log" + n + "-" + i);
                        assertThat(TestHg.run(dir, "clone", "-q", "-U", src.toString(), repos[i].toString()).rc()).isZero();
                        assertThat(TestHg.run(repos[i], "-R", repos[i].toString(), "phase", "-f", "-d", "-r", "0").rc()).isZero();
                        Files.writeString(repos[i].resolve(".hg/hgrc"), "[web]\nallow_push = *\npush_ssl = False\n[phases]\npublish = false\n[hooks]\n"
                                + "prepushkey = echo PK; env | grep '^HG_' | grep -v '^HG_TXNID\\|^HG_URL\\|^HG_PENDING\\|^HG_HOOKNAME' | sort >> "
                                + logs[i] + exit + "\n");
                    }
                    n++;
                    List<String> x;
                    try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, repos[0], List.of())) {
                        x = new ArrayList<>(parts(post(serve.port, e.getValue()).body()));
                        x.removeIf("output | "::equals); // 빈 output 파트는 보이는 것이 없다(S07 C-3)
                    }
                    x.add("env " + (Files.exists(logs[0]) ? Files.readString(logs[0]) : ""));
                    List<String> y = new ArrayList<>(parts(ours(repos[1], e.getValue()).body()));
                    y.removeIf("output | "::equals);
                    y.add("env " + (Files.exists(logs[1]) ? Files.readString(logs[1]) : ""));
                    if (!x.equals(y)) {
                        diffs.add(e.getKey() + exit + "\n  hg:   " + String.join(" || ", x).replace("\n", "\\n") + "\n  우리: "
                                + String.join(" || ", y).replace("\n", "\\n"));
                    }
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void theReplyPartsOfAPushWithHookOutputMatchHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("w3http2");
        try {
            Path src = source(dir);
            byte[] two = bundle(src, dir, "none-v2");
            // 응답 파트를 받으려면 replycaps 가 있어야 한다: 파일의 파트 앞에 끼운다
            byte[] caps = "HG20\nerror=abort".getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(two, 0, 8 + ByteBuffer.wrap(two, 4, 4).getInt());
            o.writeBytes(ByteBuffer.allocate(4).putInt(16).array());
            o.write(9);
            o.writeBytes("REPLYCAPS".getBytes(StandardCharsets.US_ASCII));
            o.writeBytes(new byte[] {0, 0, 0, 9, 0, 0});
            o.writeBytes(ByteBuffer.allocate(4).putInt(caps.length).array());
            o.writeBytes(caps);
            o.writeBytes(new byte[4]);
            int at = 8 + ByteBuffer.wrap(two, 4, 4).getInt();
            o.write(two, at, two.length - at);
            byte[] body = o.toByteArray();
            List<String> diffs = new ArrayList<>();
            int n = 0;
            for (String hooks : new String[] {
                    "[hooks]\npretxnchangegroup = echo IN\npretxnclose = echo CLOSE\ntxnclose = echo AFTER\n",
                    "[hooks]\npretxnchangegroup = echo IN\npretxnclose = echo NO; exit 1\n",
                    "[hooks]\npretxnchangegroup = echo NO; exit 1\n"}) {
                Path a = repo(dir, "real" + n, hooks);
                Path b = repo(dir, "ours" + n++, hooks);
                List<String> x;
                try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(dir, a, List.of())) {
                    x = parts(post(serve.port, body).body());
                }
                List<String> y = parts(ours(b, body).body());
                if (!x.equals(y)) {
                    diffs.add(hooks.replace("\n", " ") + "\n  hg:   " + String.join(" || ", x).replace("\n", "\\n") + "\n  우리: "
                            + String.join(" || ", y).replace("\n", "\\n"));
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
