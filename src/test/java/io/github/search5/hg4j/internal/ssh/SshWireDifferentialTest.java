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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Sends the same SSH input to {@code serve --stdio} of real hg (the standard build and the Rust build) and to the
 * server of this library, and compares standard output (read-rule gaps R3b1-10, 11, 19, 20; V09). For input that makes
 * hg die with a Python exception, only the equality of standard output and that this library ends with {@code abort:}
 * are checked (the exception text is not imitated). Cases where this library is stricter than real hg are listed with
 * their reasons in {@link #STRICTER}.
 */
@Tag("serial")
class SshWireDifferentialTest {
    private static Path work;
    private static Hg hg;
    private static String pub;
    private static String sec;

    /** Allow list: input name to reason. Cases where this library is stricter and therefore answers differently. */
    private static final Map<String, String> STRICTER = new LinkedHashMap<>();

    @BeforeAll
    static void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("v09d");
        TestHg.run(work, "init", "r");
        Path r = work.resolve("r");
        Files.writeString(r.resolve("a"), "a\n");
        TestHg.run(r, "add", "a");
        TestHg.run(r, "commit", "-m", "pub", "-d", "0 0");
        Files.writeString(r.resolve("a"), "a\nb\n");
        TestHg.run(r, "commit", "-m", "sec", "--secret", "-d", "1 0");
        Files.writeString(r.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n[phases]\npublish = False\n");
        String[] n = TestHg.run(r, "log", "--hidden", "-T", "{node}\\n").out().trim().split("\\s+");
        sec = n[0];
        pub = n[1];
        hg = Hg.open(r, OpenOptions.defaults());
        String hidden = "S05 W-14b~W-14f: 기본 범위의 secret 은 없는 것과 같은 unknown revision(hg 는 filtered revision 이라 존재를 알림)";
        for (String k : new String[] {"-1", "1", sec, sec.substring(0, 8)}) {
            STRICTER.put("lookup[" + k + "]", hidden);
        }
        STRICTER.put("lookup[.]", "S05 W-14f: 안 보이는 작업 사본 부모는 unknown(hg 는 secret node 를 답함)");
        STRICTER.put("lookup[\\xff]", "S05 W-14: key 는 보낸 바이트 그대로 에코(hg 는 UTF-8 글자로 바꿔 에코)");
        STRICTER.put("between[" + pub + "-]", "S05 W-16: 모양이 틀린 pair 는 fail(hg 는 빈 줄로 답함)");
        STRICTER.put("unbundle-heads[666F726365]", "대문자 16진 force 는 force 로 받지 않는다(hg 는 받아 heads 검사를 끔; S05 W-43, R3b1-20)");
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (hg != null) {
            hg.close();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static String frame(String cmd, String... kv) {
        StringBuilder s = new StringBuilder(cmd + "\n");
        for (int i = 0; i < kv.length; i += 2) {
            s.append(kv[i]).append(' ').append(kv[i + 1].length()).append('\n').append(kv[i + 1]);
        }
        return s.toString();
    }

    private record Out(byte[] out, String err) {
        boolean crashed() {
            return err.contains("unknown exception encountered");
        }
    }

    private static Out real(String hgBinary, String input) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$0\" -R \"$1\" serve --stdio", hgBinary, work.resolve("r").toString()));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        Path errFile = Files.createTempFile(work, "err", ".txt");
        pb.redirectError(errFile.toFile());
        Process p = pb.start();
        p.getOutputStream().write(input.getBytes(StandardCharsets.ISO_8859_1));
        p.getOutputStream().close();
        byte[] o = p.getInputStream().readAllBytes();
        p.waitFor(60, TimeUnit.SECONDS);
        return new Out(o, Files.readString(errFile, StandardCharsets.ISO_8859_1));
    }

    private static Out ours(String input) throws IOException {
        HgSshServer s = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(input.getBytes(StandardCharsets.ISO_8859_1)), out, err, false);
        return new Out(out.toByteArray(), err.toString(StandardCharsets.UTF_8));
    }

    private static String show(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) {
            int c = x & 0xff;
            s.append(c < 0x20 || c > 0x7e ? String.format("\\x%02x", c) : String.valueOf((char) c));
            if (s.length() > 200) {
                break;
            }
        }
        return s.toString();
    }

    private void compare(Map<String, String> inputs) throws Exception {
        List<String> diffs = new ArrayList<>();
        String rust = TestHg.rustAvailable() ? TestHg.RUST : null;
        for (Map.Entry<String, String> e : inputs.entrySet()) {
            Out py = real("/usr/bin/hg", e.getValue());
            Out o = ours(e.getValue());
            if (rust != null) {
                Out rs = real(rust, e.getValue());
                if (!java.util.Arrays.equals(py.out(), rs.out()) && !(py.crashed() && rs.crashed())) {
                    diffs.add(e.getKey() + ": 두 hg 가 다름 py=" + show(py.out()) + " rs=" + show(rs.out()));
                }
            }
            if (STRICTER.containsKey(e.getKey())) {
                continue;
            }
            if (py.crashed()) {
                if (!java.util.Arrays.equals(py.out(), o.out()) || !o.err().contains("abort: ")) {
                    diffs.add(e.getKey() + ": hg 는 예외로 죽음, 우리 출력=" + show(o.out()) + " err=" + o.err().trim());
                }
            } else if (!java.util.Arrays.equals(py.out(), o.out())) {
                diffs.add(e.getKey() + ": hg=" + show(py.out()) + " 우리=" + show(o.out()) + " (hg err=" + py.err().trim() + ", 우리 err=" + o.err().trim() + ")");
            }
        }
        assertThat(diffs).isEmpty();
    }

    private static final String ZERO = "0".repeat(40);

    @Test
    void lookupKeys() throws Exception {
        Map<String, String> in = new LinkedHashMap<>();
        for (String k : new String[] {"99999999999999999999", "9".repeat(300), "-0", "0x10", "１", "001", "0", "-1", "-2", "1", "2", "", "tip", ".", "null", "ÿ", "\u0000", "1\n", " 1", "+1", "1 ",
                pub.substring(0, 4), pub.substring(0, 3), pub.toUpperCase(java.util.Locale.ROOT), pub.substring(0, 12).toUpperCase(java.util.Locale.ROOT), pub, sec, sec.substring(0, 8), "f", "ffffffff", "a".repeat(41), "a".repeat(300)}) {
            in.put("lookup[" + show(k.getBytes(StandardCharsets.ISO_8859_1)) + "]", frame("lookup", "key", k) + "heads\n");
        }
        compare(in);
    }

    @Test
    void nodeListArgumentsOfKnownBetweenAndBranches() throws Exception {
        Map<String, String> in = new LinkedHashMap<>();
        String p = pub;
        String[] lists = {"", p, p + " " + p, p + "  " + p, p + " ", " " + p, p.toUpperCase(java.util.Locale.ROOT), p.substring(1), p + "0", p + " " + sec, ZERO, "z".repeat(40), p + " " + "1".repeat(40)};
        for (String l : lists) {
            String lab = show(l.getBytes(StandardCharsets.ISO_8859_1));
            in.put("known[" + lab + "]", frame("known", "nodes", l) + "heads\n");
            in.put("branches[" + lab + "]", frame("branches", "nodes", l) + "heads\n");
            in.put("changegroup[" + lab + "]", frame("changegroup", "roots", l) + "heads\n");
        }
        in.put("known[none]", "known\nheads\n");
        in.put("branches[none]", "branches\nheads\n");
        String[] pairs = {"", p + "-" + p, p + "-" + ZERO, p + "-" + p + " " + p + "-" + p, p, p + "-", "-" + p, p + "-" + sec, p + "-" + p + " ", p.toUpperCase(java.util.Locale.ROOT) + "-" + p};
        for (String l : pairs) {
            in.put("between[" + show(l.getBytes(StandardCharsets.ISO_8859_1)) + "]", frame("between", "pairs", l) + "heads\n");
        }
        compare(in);
    }

    @Test
    void batchCmdsStructure() throws Exception {
        Map<String, String> in = new LinkedHashMap<>();
        for (String c : new String[] {"heads x:y=1", "lookup =v", "lookup key=a:", "heads x=1", ";", "heads;heads", "heads;", ";heads", "heads ;heads", "lookup key=a:cb;heads", "lookup key=a:x", "lookup key=:s", "lookup key=a:c;b",
                "lookup key=" + pub, "lookup key=" + pub + ",heads", "lookup key=" + pub + ";lookup key=" + pub, "known nodes=", "known nodes=" + pub, "known nodes=" + pub + " " + pub, "bogus", "lookup", "heads,", ",heads", "heads x", "heads =", "lookup key=a=b"}) {
            in.put("batch[" + c + "]", frame("batch", "cmds", c) + "heads\n");
        }
        compare(in);
    }

    @Test
    void unbundleHeadsArgumentShapes() throws Exception {
        Map<String, String> in = new LinkedHashMap<>();
        String force = "666f726365";
        String hashed = HexOf.hex("hashed") + HexOf.hex(" ");
        for (String h : new String[] {force, "666F726365", "", HexOf.hex("hashed " + "0".repeat(40)), HexOf.hex("hashed " + "0".repeat(39)), HexOf.hex("hashed " + "0".repeat(41)), HexOf.hex("hashed " + "A".repeat(40)), HexOf.hex("hashed"), HexOf.hex(pub), HexOf.hex(pub + pub), HexOf.hex("force" + pub), "6", "zz", HexOf.hex("hashed") + "20"}) {
            in.put("unbundle-heads[" + h + "]", frame("unbundle", "heads", h) + "0\nheads\n");
        }
        compare(in);
    }

    /**
     * The {@code lheads} and largefiles commands (S09): with the extension off, {@code lheads} answers empty text and
     * the rest are unknown commands; with it on, {@code lheads} answers the same text as {@code heads}.
     */
    @Test
    void lheadsAndLargefileCommandsWithTheExtensionOffAndOn() throws Exception {
        Path hgrc = work.resolve("r/.hg/hgrc");
        String original = Files.readString(hgrc);
        try {
            for (String rc : new String[] {"", "[extensions]\nlargefiles =\n"}) {
                Files.writeString(hgrc, original + rc);
                Map<String, String> in = new LinkedHashMap<>();
                in.put("lheads[" + rc.length() + "]", "lheads\nheads\n");
                in.put("statlfile[" + rc.length() + "]", frame("statlfile", "sha", ZERO) + "heads\n");
                in.put("statlfile-upper[" + rc.length() + "]", frame("statlfile", "sha", "A".repeat(40)) + "heads\n");
                in.put("getlfile-missing[" + rc.length() + "]", frame("getlfile", "sha", ZERO) + "heads\n");
                if (rc.isEmpty()) {
                    // with the extension off the argument lines are read as commands, as Mercurial does (the body of putlfile would be read with it on)
                    in.put("putlfile-off", frame("putlfile", "sha", ZERO) + "heads\n");
                }
                in.put("heads[" + rc.length() + "]", "heads\n");
                compare(in);
            }
        } finally {
            Files.writeString(hgrc, original);
        }
    }

    /**
     * Shapes of reading the clonebundles manifest (R3b1-18): trimming of line ends, empty lines, leading whitespace,
     * filtering of peer-bundle-cache lines, NUL, a large file, and a directory or link in place of the file.
     */
    @Test
    void clonebundlesManifestShapes() throws Exception {
        Path manifest = work.resolve("r/.hg/clonebundles.manifest");
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("plain", "http://x/a.hg BUNDLESPEC=gzip-v2\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("crlf", "a\r\nb\r\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("cr", "a\rb\r".getBytes(StandardCharsets.ISO_8859_1));
        files.put("noeol", "http://x/a.hg".getBytes(StandardCharsets.ISO_8859_1));
        files.put("empty", new byte[0]);
        files.put("blank-lines", "\n\nhttp://x\n\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("lead-space", " http://x/a.hg\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("peer", "peer-bundle-cache://x BUNDLESPEC=gzip-v2\nhttp://y\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("PEER", "PEER-BUNDLE-CACHE://x\nhttp://y\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("nul", "a\u0000b\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("ws-only", "   \n\t\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("tab", "http://x\tBUNDLESPEC=a\n".getBytes(StandardCharsets.ISO_8859_1));
        files.put("peer-lead", " peer-bundle-cache://x\n".getBytes(StandardCharsets.ISO_8859_1));
        byte[] big = new byte[100000 + 10];
        java.util.Arrays.fill(big, (byte) 'a');
        big[big.length - 1] = '\n';
        files.put("big", big);
        try {
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                Files.write(manifest, f.getValue());
                compare(Map.of("clonebundles[" + f.getKey() + "]", "clonebundles\nheads\n"));
            }
        } finally {
            Files.deleteIfExists(manifest);
        }
    }

    private static final class HexOf {
        static String hex(String s) {
            return java.util.HexFormat.of().formatHex(s.getBytes(StandardCharsets.ISO_8859_1));
        }
    }
}
