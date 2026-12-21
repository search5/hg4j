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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Differential test of the hook order and the bookmarks file for diverged names and deletion of missing names in a
 * bundle2 {@code bookmarks} part. The same request is sent to {@code serve --stdio} of real hg 7.2 and to this SSH
 * server, and the order of the values the hooks receive and the bytes of the bookmarks file afterwards are compared.
 */
class BookmarksPartHooksDifferentialTest {
    private static final HexFormat HEX = HexFormat.of();

    private static byte[] i32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static byte[] part(String type, byte[] payload, int id) {
        byte[] h = cat(new byte[] {(byte) type.length()}, type.getBytes(StandardCharsets.US_ASCII), i32(id), new byte[] {0, 0});
        return cat(i32(h.length), h, payload.length == 0 ? new byte[0] : cat(i32(payload.length), payload), i32(0));
    }

    private static byte[] entry(String name, byte[] node) {
        return entry(name.getBytes(StandardCharsets.UTF_8), node);
    }

    private static byte[] entry(byte[] n, byte[] node) {
        return cat(node, new byte[] {(byte) (n.length >> 8), (byte) n.length}, n);
    }

    private static byte[] request(byte[] bookmarksPayload) {
        byte[] body = cat("HG20".getBytes(StandardCharsets.US_ASCII), i32(0),
                part("REPLYCAPS", "HG20\nchangegroup=01,02,03\npushkey".getBytes(StandardCharsets.ISO_8859_1), 0),
                part("BOOKMARKS", bookmarksPayload, 1), i32(0));
        return cat("unbundle\nheads 10\n666f726365".getBytes(StandardCharsets.ISO_8859_1), (body.length + "\n").getBytes(StandardCharsets.ISO_8859_1),
                body, "0\n".getBytes(StandardCharsets.ISO_8859_1));
    }

    private record Fx(Path repo, Path log, byte[] n0, byte[] n1) {}

    private static Fx fx(Path work, String name) throws Exception {
        Path repo = work.resolve(name);
        assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
        for (int i = 0; i < 2; i++) {
            Files.writeString(repo.resolve("f"), "x" + i + "\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c" + i, "-u", "t", "-d", i + " 0").rc()).isZero();
        }
        String[] n = TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node}\\n", "-r", "0:1").out().trim().split("\n");
        Path log = work.resolve(name + ".log");
        String l = log.toString();
        Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\n"
                + "prepushkey.t = echo \"prepushkey $HG_NAMESPACE $HG_KEY old=$HG_OLD new=$HG_NEW\" >> " + l + "\n"
                + "pushkey.t = echo \"pushkey $HG_NAMESPACE $HG_KEY ret=$HG_RET\" >> " + l + "\n"
                + "pretxnclose-bookmark.t = echo \"pretxnclose-bookmark $HG_BOOKMARK old=$HG_OLDNODE new=$HG_NODE\" >> " + l + "\n"
                + "txnclose-bookmark.t = echo \"txnclose-bookmark $HG_BOOKMARK\" >> " + l + "\n"
                + "pretxnclose.t = echo pretxnclose >> " + l + "\n"
                + "txnclose.t = echo txnclose >> " + l + "\n");
        // A stored line that is not UTF-8: rewriting the file turns it into UTF-8.
        Files.write(repo.resolve(".hg/bookmarks"), cat((n[0] + " raw").getBytes(StandardCharsets.US_ASCII), new byte[] {(byte) 0xe9},
                "name\n".getBytes(StandardCharsets.US_ASCII)));
        return new Fx(repo, log, HEX.parseHex(n[0]), HEX.parseHex(n[1]));
    }

    private static String run(Fx f, byte[] input, boolean real) throws Exception {
        byte[] errBytes;
        if (real) {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg -R \"$0\" serve --stdio", f.repo().toString());
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            p.getOutputStream().write(input);
            p.getOutputStream().close();
            errBytes = p.getInputStream().readAllBytes();
            p.waitFor(60, TimeUnit.SECONDS);
        } else {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (Hg hg = Hg.open(f.repo(), OpenOptions.defaults())) {
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(input), out, new ByteArrayOutputStream(), false);
            }
            errBytes = out.toByteArray();
        }
        String reply = new String(errBytes, StandardCharsets.ISO_8859_1);
        int abort = reply.indexOf("cannot accept divergent");
        // For a non-UTF-8 name, the hook environment variable carries the original bytes in hg but the decoded UTF-8
        // here (case 337: Java cannot hold them), so the two logs are normalized to the same text before comparing.
        return (Files.exists(f.log()) ? Files.readString(f.log(), StandardCharsets.ISO_8859_1).replace("\u00c3\u00a9", "\u00e9")
                        .replace(HEX.formatHex(f.n0()), "N0").replace(HEX.formatHex(f.n1()), "N1") : "")
                + "bookmarks=" + HEX.formatHex(Files.readAllBytes(f.repo().resolve(".hg/bookmarks"))).replace(HEX.formatHex(f.n0()), "N0")
                + (abort >= 0 ? " 응답에 갈라진 이름 중단 글" : " 응답에 중단 글 없음");
    }

    @Test
    void divergentNameAndMissingNameDeleteRunTheSameHooksAndFileAsHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("bmparthooks");
        try {
            List<String> diffs = new ArrayList<>();
            for (String scene : new String[] {"divergent", "deleteMissing", "deleteMissingRaw", "deleteMissingUtf8Name"}) {
                Fx real = fx(work, scene + "-real");
                Fx ours = fx(work, scene + "-ours");
                byte[] absent = HEX.parseHex("ff".repeat(20));
                byte[] payload = switch (scene) {
                    case "divergent" -> entry("a@b", real.n1());
                    case "deleteMissingRaw" -> entry(new byte[] {'n', (byte) 0xe9, 'w'}, absent); // a name that is not UTF-8 (differs from the stored raw\xe9name)
                    case "deleteMissingUtf8Name" -> entry("n\u00e9w", absent);
                    default -> entry("nope", absent);
                };
                String a = run(real, request(payload), true);
                String b = run(ours, request(scene.equals("divergent") ? entry("a@b", ours.n1()) : payload), false);
                if (!a.equals(b)) {
                    diffs.add(scene + "\n  hg:   " + a.replace("\n", " | ") + "\n  우리: " + b.replace("\n", " | "));
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static byte[] pushkeyPart(int id, String... kv) {
        ByteArrayOutputStream sizes = new ByteArrayOutputStream();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int i = 0; i < kv.length; i += 2) {
            sizes.write(kv[i].length());
            sizes.write(kv[i + 1].length());
            data.writeBytes((kv[i] + kv[i + 1]).getBytes(StandardCharsets.US_ASCII));
        }
        byte[] h = cat(new byte[] {7}, "PUSHKEY".getBytes(StandardCharsets.US_ASCII), i32(id), new byte[] {(byte) (kv.length / 2), 0},
                sizes.toByteArray(), data.toByteArray());
        return cat(i32(h.length), h, i32(0));
    }

    /** Lower-cases the part name so that the part becomes advisory. */
    private static byte[] advisory(byte[] part) {
        byte[] p = part.clone();
        for (int i = 5; i < 12; i++) {
            p[i] = (byte) (p[i] | 0x20);
        }
        return p;
    }

    private static byte[] frame(byte[]... parts) {
        byte[] body = cat("HG20".getBytes(StandardCharsets.US_ASCII), i32(0),
                part("REPLYCAPS", "HG20\nchangegroup=01,02,03\npushkey".getBytes(StandardCharsets.ISO_8859_1), 0), cat(parts), i32(0));
        return cat("unbundle\nheads 10\n666f726365".getBytes(StandardCharsets.ISO_8859_1), (body.length + "\n").getBytes(StandardCharsets.ISO_8859_1),
                body, "0\n".getBytes(StandardCharsets.ISO_8859_1));
    }

    /**
     * A {@code prepushkey} that runs after an earlier part has moved a bookmark sees {@code HG_BOOKMARK_MOVED=1}, as in
     * hg 7.2 (S03 H-14).
     */
    @Test
    void prepushkeyAfterAnEarlierBookmarkPartSeesBookmarkMovedAsHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("bmmoved");
        try {
            List<String> diffs = new ArrayList<>();
            for (String scene : new String[] {"pushkeyThenPushkey", "bookmarksPartThenPushkey", "oneBookmarksPartTwoNames",
                    "pushkeyThenPhases", "bookmarksPartThenPhases", "phasesThenPushkey",
                    "deleteMissingThenPushkey", "failedPushkeyThenPushkey"}) {
                List<String> logs = new ArrayList<>();
                for (boolean real : new boolean[] {true, false}) {
                    Fx f = fx(work, scene + real);
                    Files.writeString(f.repo().resolve(".hg/hgrc"), "[hooks]\n"
                            + "prepushkey.t = echo \"prepushkey $HG_KEY bm=${HG_BOOKMARK_MOVED-unset}\" >> " + f.log() + "\n"
                            + "pushkey.t = echo \"pushkey $HG_KEY bm=${HG_BOOKMARK_MOVED-unset}\" >> " + f.log() + "\n"
                            + "pretxnclose.t = echo \"pretxnclose bm=${HG_BOOKMARK_MOVED-unset}\" >> " + f.log() + "\n");
                    String tip = HEX.formatHex(f.n1());
                    byte[] x = pushkeyPart(1, "namespace", "bookmarks", "key", "x", "old", "", "new", tip);
                    byte[] y = pushkeyPart(2, "namespace", "bookmarks", "key", "y", "old", "", "new", tip);
                    byte[] ph = pushkeyPart(2, "namespace", "phases", "key", tip, "old", "1", "new", "0");
                    byte[] input = switch (scene) {
                        case "pushkeyThenPhases" -> frame(x, ph);
                        case "bookmarksPartThenPhases" -> frame(part("BOOKMARKS", entry("x", f.n1()), 1), ph);
                        case "phasesThenPushkey" -> frame(ph, y);
                        case "deleteMissingThenPushkey" -> frame(part("BOOKMARKS", entry("nope", HEX.parseHex("ff".repeat(20))), 1), y);
                        case "failedPushkeyThenPushkey" -> frame(advisory(pushkeyPart(1, "namespace", "bookmarks", "key", "x", "old", tip,
                                "new", HEX.formatHex(f.n0()))), y);
                        case "pushkeyThenPushkey" -> frame(x, y);
                        case "bookmarksPartThenPushkey" -> frame(part("BOOKMARKS", entry("x", f.n1()), 1), y);
                        default -> frame(part("BOOKMARKS", cat(entry("x", f.n1()), entry("y", f.n1())), 1));
                    };
                    run(f, input, real);
                    logs.add(Files.exists(f.log()) ? Files.readString(f.log()) : "");
                }
                if (!logs.get(0).equals(logs.get(1)) || logs.get(0).isEmpty()) {
                    diffs.add(scene + "\n  hg:   " + logs.get(0).replace("\n", " | ") + "\n  우리: " + logs.get(1).replace("\n", " | "));
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
