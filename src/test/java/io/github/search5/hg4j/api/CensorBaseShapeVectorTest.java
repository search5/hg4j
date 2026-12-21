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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** S04 E-37b ({@code vectors/S04/censor-base.json}): the outcome for each shape of a delta whose base is a censored revision. */
@Tag("slow")
class CensorBaseShapeVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    private static String hg(Path dir, String... args) throws Exception {
        List<String> full = new ArrayList<>(List.of("--config", "extensions.censor=", "--config", "extensions.strip=",
                "--config", "ui.username=t", "--config", "format.use-persistent-nodemap=false"));
        full.addAll(List.of(args));
        TestHg.Out o = TestHg.run(dir, full.toArray(String[]::new));
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out();
    }

    private static byte[] chunk(byte[] body) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        new DataOutputStream(o).writeInt(body.length + 4);
        o.write(body);
        return o.toByteArray();
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static byte[] entry(String version, byte[][] nodes, byte[] link, byte[] base, byte[] delta) throws IOException {
        byte[] head = join(nodes[1], nodes[0], new byte[20]);
        if (!version.equals("01")) {
            head = join(head, base);
        }
        head = join(head, link);
        if (version.equals("03")) {
            head = join(head, new byte[2]);
        }
        return chunk(join(head, delta));
    }

    private static byte[] replaceAll(byte[] old, byte[] now) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(o);
        d.writeInt(0);
        d.writeInt(old.length);
        d.writeInt(now.length);
        d.write(now);
        return o.toByteArray();
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> all = Files.walk(from)) {
            for (Path p : all.toList()) {
                Files.copy(p, to.resolve(from.relativize(p).toString()), StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    @Test
    void e37bDeltaAgainstACensoredBase() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("censorbase");
        List<String> wrong = new ArrayList<>();
        try {
            for (var s : Json.map(Vectors.json("S04", "censor-base.json")).entrySet()) {
                Map<String, Object> sc = Json.map(s.getValue());
                Path orig = work.resolve(s.getKey() + "-orig");
                Files.createDirectories(orig);
                hg(orig, "init", ".");
                int i = 0;
                for (String key : new String[] {"old", "new"}) {
                    Files.write(orig.resolve("f"), HEX.parseHex((String) sc.get(key)));
                    hg(orig, "commit", "-A", "-m", "c" + i++, "-d", "0 0", "-u", "t");
                }
                Path recv = work.resolve(s.getKey() + "-recv");
                copy(orig, recv);
                hg(recv, "censor", "-r", "0", "-t", s.getKey().equals("oneline") ? "removed by admin" : "x", "f");
                hg(recv, "update", "-q", "null");
                hg(recv, "strip", "--no-backup", "-r", "1");
                Map<String, Object> nodes = Json.map(sc.get("nodes"));
                byte[][][] n = new byte[3][2][];
                byte[][][] texts = new byte[2][2][];
                String[] keys = {"c", "m", "f"};
                for (int k = 0; k < 3; k++) {
                    for (int r = 0; r < 2; r++) {
                        n[k][r] = HEX.parseHex((String) Json.list(nodes.get(keys[k])).get(r));
                        if (k < 2) {
                            TestHg.Bytes b = TestHg.runBinary("/usr/bin/hg", orig, "debugdata", k == 0 ? "-c" : "-m", "" + r);
                            assertThat(b.rc()).isZero();
                            texts[k][r] = b.out();
                        }
                    }
                }
                int t = 0;
                for (var c : Json.map(sc.get("cases")).entrySet()) {
                    String name = c.getKey();
                    String version = name.substring(name.length() - 2);
                    Map<String, Object> want = Json.map(c.getValue());
                    byte[] base = name.startsWith("full-text-base-null") ? new byte[20] : n[2][0];
                    byte[] end = new byte[4];
                    byte[] cg = new byte[0];
                    for (int k = 0; k < 2; k++) {
                        cg = join(cg, entry(version, n[k], n[0][1], n[k][0], replaceAll(texts[k][0], texts[k][1])), end);
                    }
                    if (version.equals("03")) {
                        cg = join(cg, end);
                    }
                    cg = join(cg, chunk(new byte[] {'f'}),
                            entry(version, n[2], n[0][1], base, HEX.parseHex((String) want.get("delta"))), end, end);
                    byte[] file;
                    if (version.equals("01")) {
                        file = join("HG10UN".getBytes(StandardCharsets.US_ASCII), cg);
                    } else {
                        byte[] head = join(new byte[] {11}, "CHANGEGROUP".getBytes(StandardCharsets.US_ASCII), end,
                                new byte[] {1, 0, 7, 2}, ("version" + version).getBytes(StandardCharsets.US_ASCII));
                        file = join("HG20".getBytes(StandardCharsets.US_ASCII), end, chunk4(head.length), head, chunk4(cg.length), cg,
                                end, end);
                    }
                    Path target = work.resolve(s.getKey() + "-" + t++);
                    copy(recv, target);
                    Path bundle = work.resolve(target.getFileName() + ".hg");
                    Files.write(bundle, file);
                    String message = "";
                    boolean accepted = true;
                    try (Hg h = Hg.open(target, OpenOptions.defaults().environment(HgEnvironment.builder()
                            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()))) {
                        h.unbundle().setSource(bundle).call();
                    } catch (Exception e) {
                        accepted = false;
                        message = String.valueOf(e.getMessage());
                    }
                    int revs = hg(target, "log", "-T", ".").length();
                    List<Object> error = Json.list(want.get("error"));
                    String expected = error.isEmpty() ? "" : ((String) error.get(error.size() - 1)).substring("abort: ".length());
                    if (accepted != (((Number) want.get("status")).intValue() == 0) || !message.contains(expected)
                            || revs != ((Number) want.get("revs")).intValue()) {
                        wrong.add(s.getKey() + " " + name + ": " + accepted + " " + revs + " " + message);
                    }
                }
            }
            assertThat(wrong).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * S04 E-37b: the two rejection messages of the path where a large delta (over 8 MiB) is spooled to a file, and {@code censor.policy=ignore}.
     * Compared with the {@code unbundle} of a real hg.
     */
    @Test
    void e37bLargeDeltaAgainstACensoredBase() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("censorbig");
        List<String> wrong = new ArrayList<>();
        try {
            Path orig = work.resolve("orig");
            Files.createDirectories(orig);
            hg(orig, "init", ".");
            Files.writeString(orig.resolve("f"), "secret\n");
            hg(orig, "commit", "-A", "-m", "c0", "-d", "0 0", "-u", "t");
            byte[] big = ("y".repeat(1023) + "\n").repeat(9 * 1024).getBytes(StandardCharsets.US_ASCII);
            Files.write(orig.resolve("f"), big);
            hg(orig, "commit", "-m", "c1", "-d", "0 0", "-u", "t");
            Path recv = work.resolve("recv");
            copy(orig, recv);
            hg(recv, "censor", "-r", "0", "-t", "x", "f");
            hg(recv, "update", "-q", "null");
            hg(recv, "strip", "--no-backup", "-r", "1");
            byte[][][] n = new byte[3][2][];
            byte[][][] texts = new byte[2][2][];
            for (int r = 0; r < 2; r++) {
                n[0][r] = HEX.parseHex(hg(orig, "log", "-r", "" + r, "-T", "{node}"));
                n[1][r] = HEX.parseHex(hg(orig, "log", "-r", "" + r, "-T", "{manifest.node}"));
                for (int k = 0; k < 2; k++) {
                    TestHg.Bytes b = TestHg.runBinary("/usr/bin/hg", orig, "debugdata", k == 0 ? "-c" : "-m", "" + r);
                    assertThat(b.rc()).isZero();
                    texts[k][r] = b.out();
                }
                String line = hg(orig, "manifest", "--debug", "-r", "" + r).trim();
                n[2][r] = HEX.parseHex(line.substring(0, 40));
            }
            int marker = "\u0001\ncensored: x\n\u0001\n".length();
            ByteArrayOutputStream append = new ByteArrayOutputStream();
            DataOutputStream a = new DataOutputStream(append);
            a.writeInt(marker);
            a.writeInt(marker);
            a.writeInt(big.length);
            a.write(big);
            byte[] whole = replaceAll(new byte[marker], big);
            int t = 0;
            for (byte[] delta : new byte[][] {whole, append.toByteArray()}) {
                for (String version : new String[] {"01", "02", "03"}) {
                    for (String policy : new String[] {"abort", "ignore"}) {
                        byte[] end = new byte[4];
                        byte[] cg = new byte[0];
                        for (int k = 0; k < 2; k++) {
                            cg = join(cg, entry(version, n[k], n[0][1], n[k][0], replaceAll(texts[k][0], texts[k][1])), end);
                        }
                        if (version.equals("03")) {
                            cg = join(cg, end);
                        }
                        cg = join(cg, chunk(new byte[] {'f'}), entry(version, n[2], n[0][1], n[2][0], delta), end, end);
                        byte[] file = join("HG10UN".getBytes(StandardCharsets.US_ASCII), cg);
                        if (!version.equals("01")) {
                            byte[] head = join(new byte[] {11}, "CHANGEGROUP".getBytes(StandardCharsets.US_ASCII), end,
                                    new byte[] {1, 0, 7, 2}, ("version" + version).getBytes(StandardCharsets.US_ASCII));
                            file = join("HG20".getBytes(StandardCharsets.US_ASCII), end, chunk4(head.length), head, chunk4(cg.length), cg,
                                    end, end);
                        }
                        Path bundle = work.resolve(t + ".hg");
                        Files.write(bundle, file);
                        Path theirs = work.resolve("hg" + t);
                        Path ours = work.resolve("us" + t++);
                        copy(recv, theirs);
                        copy(recv, ours);
                        for (Path p : new Path[] {theirs, ours}) {
                            Files.writeString(p.resolve(".hg/hgrc"), "[censor]\npolicy=" + policy + "\n");
                        }
                        TestHg.Out o = TestHg.run(theirs, "unbundle", bundle.toString());
                        assertThat(o.rc()).as(o.out()).isNotZero();
                        String want = o.out().lines().filter(l -> l.startsWith("abort: ")).findFirst().orElse(o.out()).substring("abort: ".length());
                        String got = "받아들임";
                        try (Hg h = Hg.open(ours)) {
                            h.unbundle().setSource(bundle).call();
                        } catch (Exception e) {
                            got = String.valueOf(e.getMessage());
                        }
                        if (!got.contains(want) || hg(ours, "log", "-T", ".").length() != 1) {
                            wrong.add(version + " " + policy + " " + delta.length + ": hg " + want + " / 우리 " + got);
                        }
                    }
                }
            }
            assertThat(wrong).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static byte[] chunk4(int value) {
        return java.nio.ByteBuffer.allocate(4).putInt(value).array();
    }
}
