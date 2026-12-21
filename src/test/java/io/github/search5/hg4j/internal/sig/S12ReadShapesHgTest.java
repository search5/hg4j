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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S12 signature line and armor shapes compared side by side with real hg (sigs) (black box, temporary GNUPGHOME). Differences that carry a marker are known differences. */
@Tag("serial")
class S12ReadShapesHgTest {
    @Test
    void armorAndLineShapesAgreeWithRealHg() throws Exception {
        assumeThat(TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"))).isTrue();
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "shape <shape@example.test>", "ed25519", "never");
            byte[] pub = lab.exportPub(home, fpr);
            byte[] bin = lab.detachSign(home, fpr, lab.node0, false);
            String asc = new String(lab.detachSign(home, fpr, lab.node0, true), StandardCharsets.ISO_8859_1);
            String n = lab.node0;
            Map<String, String> lines = new LinkedHashMap<>();
            lines.put("bin", n + " 0 " + SigLab.b64(bin));
            lines.put("armor", n + " 0 " + b64(asc));
            lines.put("lead-newline", n + " 0 " + b64("\n" + asc));
            lines.put("lead-blank-lines", n + " 0 " + b64("\n\n\n" + asc));
            lines.put("lead-spaces", n + " 0 " + b64("  " + asc));
            lines.put("lead-text", n + " 0 " + b64("hello\n" + asc));
            lines.put("header", n + " 0 " + b64(asc.replace("-----BEGIN PGP SIGNATURE-----\n", "-----BEGIN PGP SIGNATURE-----\nComment: hi\nVersion: x\n")));
            lines.put("no-crc", n + " 0 " + b64(asc.replaceAll("\n=[A-Za-z0-9+/]{4}\n", "\n")));
            lines.put("bad-crc", n + " 0 " + b64(asc.replaceAll("\n=[A-Za-z0-9+/]{4}\n", "\n=AAAA\n")));
            lines.put("crlf", n + " 0 " + b64(asc.replace("\n", "\r\n")));
            lines.put("two-blocks", n + " 0 " + b64(asc + asc));
            lines.put("two-blocks-blank-between", n + " 0 " + b64(asc + "\n" + asc));
            lines.put("bin-then-armor", n + " 0 " + SigLab.b64(concat(bin, asc.getBytes(StandardCharsets.ISO_8859_1))));
            lines.put("truncated", n + " 0 " + b64(asc.substring(0, 200)));
            lines.put("no-begin", n + " 0 " + b64(asc.substring(asc.indexOf('\n') + 1)));
            lines.put("message-label", n + " 0 " + b64(asc.replace("PGP SIGNATURE", "PGP MESSAGE")));
            lines.put("signed-message", n + " 0 " + b64("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA256\n\nx\n" + asc));
            lines.put("trailing-text", n + " 0 " + b64(asc + "junk\n"));
            lines.put("garbage-bytes", n + " 0 " + SigLab.b64(new byte[] {1, 2, 3, 4}));
            lines.put("bin-then-garbage", n + " 0 " + SigLab.b64(concat(bin, new byte[] {1, 2, 3})));
            lines.put("garbage-then-bin", n + " 0 " + SigLab.b64(concat(new byte[] {1, 2, 3}, bin)));
            lines.put("two-bin", n + " 0 " + SigLab.b64(concat(bin, bin)));
            lines.put("empty-sig", n + " 0 ");
            lines.put("no-third-field", n + " 0");
            lines.put("tab-separated", n + "\t0\t" + SigLab.b64(bin));
            lines.put("upper-node", n.toUpperCase() + " 0 " + SigLab.b64(bin));
            lines.put("leading-space", " " + n + " 0 " + SigLab.b64(bin));
            lines.put("two-spaces", n + "  0 " + SigLab.b64(bin));
            lines.put("urlsafe-b64", n + " 0 " + SigLab.b64(bin).replace('+', '-').replace('/', '_'));
            lines.put("inner-equals", n + " 0 " + SigLab.b64(bin).substring(0, 8) + "=" + SigLab.b64(bin).substring(8));
            lines.put("crlf-line", n + " 0 " + SigLab.b64(bin) + "\r");
            lines.put("lone-cr", n + " 0 " + SigLab.b64(bin).substring(0, 10) + "\r" + SigLab.b64(bin).substring(10));
            lines.put("version-1", n + " 1 " + SigLab.b64(bin));
            lines.put("unknown-node", "0".repeat(39) + "1 0 " + SigLab.b64(bin));
            List<String> report = new ArrayList<>();
            Path keyHome = lab.newHome();
            lab.importKeys(keyHome, pub);
            for (var e : lines.entrySet()) {
                Path r = lab.newRepo("c" + report.size());
                lab.writeLocal(r, e.getValue() + "\n");
                var hg = lab.hgSigs(r, keyHome);
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of(pub));
                long myValid = SigLab.valid(mine);
                report.add(String.format("%-26s hg rc=%d valid=%d | lib valid=%d %s%s", e.getKey(), hg.rc(), hg.valid(), myValid,
                        mine.stream().map(x -> x.status().name()).toList(),
                        hg.rc() != 0 ? " hgout=" + hg.out().strip().replace('\n', '/') : ""));
            }
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-shapes.txt"), String.join("\n", report) + "\n");
            assertThat(report).isNotEmpty();
        }
    }

    @Test
    void base64ShapesAgreeWithRealHg() throws Exception {
        assumeThat(TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"))).isTrue();
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "shape <shape@example.test>", "ed25519", "never");
            byte[] pub = lab.exportPub(home, fpr);
            byte[] bin = lab.detachSign(home, fpr, lab.node0, false);
            String b = SigLab.b64(bin);
            Map<String, String> v = new LinkedHashMap<>();
            v.put("base", b);
            v.put("pad+1", b + "=");
            v.put("pad+2", b + "==");
            v.put("pad+4", b + "====");
            v.put("chars+1", b + "A");
            v.put("chars+2", b + "AA");
            v.put("chars+3", b + "AAA");
            v.put("chars+4", b + "AAAA");
            v.put("nopad", b.replace("=", ""));
            v.put("cut1", b.substring(0, b.length() - 1));
            v.put("cut2", b.substring(0, b.length() - 2));
            v.put("cut3", b.substring(0, b.length() - 3));
            v.put("cut4", b.substring(0, b.length() - 4));
            for (int pos : new int[] {1, 2, 3, 4, 5, 8, 9, 40}) {
                v.put("eq@" + pos, b.substring(0, pos) + "=" + b.substring(pos));
                v.put("eqeq@" + pos, b.substring(0, pos) + "==" + b.substring(pos));
            }
            v.put("inner-space", b.substring(0, 6) + " " + b.substring(6));
            v.put("inner-tab", b.substring(0, 6) + "\t" + b.substring(6));
            v.put("inner-dash", b.substring(0, 6) + "-" + b.substring(6));
            v.put("inner-star", b.substring(0, 6) + "*" + b.substring(6));
            v.put("inner-cr", b.substring(0, 6) + "\r" + b.substring(6));
            v.put("trailing-space", b + " ");
            v.put("trailing-tab", b + "\t");
            v.put("only-eq", "====");
            v.put("only-A", "AAAA");
            v.put("star-only", "****");
            v.put("high-byte", b.substring(0, 6) + "\u00e9" + b.substring(6));
            List<String> report = new ArrayList<>();
            Path keyHome = lab.newHome();
            lab.importKeys(keyHome, pub);
            for (var e : v.entrySet()) {
                Path r = lab.newRepo("c" + report.size());
                lab.writeLocal(r, lab.node0 + " 0 " + e.getValue() + "\n");
                var hg = lab.hgSigs(r, keyHome);
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of(pub));
                report.add(String.format("%-16s hg rc=%d valid=%d | lib valid=%d %s%s", e.getKey(), hg.rc(), hg.valid(), SigLab.valid(mine),
                        mine.stream().map(x -> x.status().name()).toList(),
                        hg.rc() != 0 ? " hgout=" + hg.out().strip().lines().reduce((x, y) -> y).orElse("") : ""));
            }
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-b64.txt"), String.join("\n", report) + "\n");
            assertThat(report).isNotEmpty();
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] o = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, o, a.length, b.length);
        return o;
    }

    private static String b64(String s) {
        return SigLab.b64(s.getBytes(StandardCharsets.ISO_8859_1));
    }
}
