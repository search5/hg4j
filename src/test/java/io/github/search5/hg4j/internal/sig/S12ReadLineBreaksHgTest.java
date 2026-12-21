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

import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SigLine.State;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;
import io.github.search5.hg4j.internal.TestHg;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.Json;

/**
 * Compares the line splitting of {@code .hgsigs} and {@code .hg/localsigs} with real hg (black box; {@code hg sigs}): two signature lines (L0 is the genuine signature of
 * revision 0, L1 of revision 1) are joined with various separator characters, and the revisions hg considers valid are recorded (the standard and Rust 7.2.4 builds agreed). This library's
 * {@link SigLineParser} interprets the same separators on two fake but well-shaped lines, and the test checks that its lines match hg's splitting. The recording is
 * {@code hg-recordings/s12-readlinebreaks.jsonl.xz} (re-recorded with {@code HG4J_HG_LIVE=1}; gpg and hg must be present).
 */
@Tag("serial")
class S12ReadLineBreaksHgTest {
    private static final String F0 = "0123456789abcdef0123456789abcdef01234567 0 AQID";
    private static final String F1 = "89abcdef0123456789abcdef0123456789abcdef 0 BAUG";

    private record Shape(String name, BinaryOperator<String> build) {}

    private static Shape shape(String name, String sep) {
        return new Shape(name, (a, b) -> a + sep + b + "\n");
    }

    private static final List<Shape> SHAPES = List.of(
            shape("lf", "\n"), shape("cr", "\r"), shape("crlf", "\r\n"), shape("lfcr", "\n\r"), shape("crcr", "\r\r"), shape("crcrlf", "\r\r\n"),
            shape("lf-blank", "\n\n"), shape("lf-crlf", "\n\r\n"), shape("ff", "\f"), shape("vt", "\u000b"), shape("fs", "\u001c"),
            shape("nel-utf8", "Â\u0085"), shape("ls-utf8", "â\u0080¨"),
            new Shape("cr-no-final-newline", (a, b) -> a + "\r" + b),
            new Shape("trailing-cr", (a, b) -> a + "\n" + b + "\r"),
            new Shape("trailing-crlf", (a, b) -> a + "\n" + b + "\r\n"),
            new Shape("leading-cr", (a, b) -> "\r" + a + "\n" + b + "\n"),
            new Shape("leading-crlf", (a, b) -> "\r\n" + a + "\n" + b + "\n"),
            new Shape("mid-cr-signature", (a, b) -> a.substring(0, a.length() - 2) + "\r" + a.substring(a.length() - 2) + "\n" + b + "\n"),
            new Shape("mid-cr-node", (a, b) -> a.substring(0, 20) + "\r" + a.substring(20) + "\n" + b + "\n"),
            new Shape("cr-after-version", (a, b) -> a.replaceFirst(" 0 ", " 0\r ") + "\n" + b + "\n"));

    /** The script of this line-shape scene (the recording key): change this text together with the procedure. */
    private static String recipe(String kind, Shape s) {
        return kind + " 줄 나누기 " + s.name() + ": 개정 0 과 1 의 진짜 서명 줄 L0, L1 을 이 모양으로 이어 .hgsigs 로 커밋(또는 .hg/localsigs 로 씀)하고"
                + " 임시 GNUPGHOME 에 공개 키를 둔 채 hg sigs; 유효 서명 줄에 찍힌 개정 n0, n1 과 종료 코드";
    }

    /** Runs one scene with real hg and gpg (only in recording mode). */
    private static Map<String, Object> hgObservation(SigLab lab, Path keyHome, byte[] l0, byte[] l1, String kind, Shape s) throws Exception {
        Path r = lab.newRepo("c-" + kind + "-" + s.name());
        byte[] content = s.build().apply(new String(l0, StandardCharsets.ISO_8859_1), new String(l1, StandardCharsets.ISO_8859_1))
                .getBytes(StandardCharsets.ISO_8859_1);
        if (kind.equals("hgsigs")) {
            Files.write(r.resolve(".hgsigs"), content);
            lab.hgOut(r, null, "add", ".hgsigs");
            lab.hgOut(r, null, "commit", "-m", "sigs", "-d", "1700000002 0");
        } else {
            Files.write(r.resolve(".hg").resolve("localsigs"), content);
        }
        SigLab.HgSigs hg = lab.hgSigs(r, keyHome);
        List<Object> valid = new ArrayList<>();
        for (String row : hg.out().lines().toList()) {
            if (row.matches(".* +\\d+:[0-9a-f]{40}")) {
                valid.add(row.contains(lab.node0) ? "n0" : row.contains(lab.node1) ? "n1" : "?");
            }
        }
        valid.sort((x, y) -> x.toString().compareTo(y.toString()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rc", (long) hg.rc());
        m.put("valid", valid);
        return m;
    }

    private static List<SigLine> ours(SigFileKind kind, Shape s) {
        List<SigLine> out = new ArrayList<>();
        SigLineParser p = new SigLineParser(kind, out::add);
        byte[] b = s.build().apply(F0, F1).getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < b.length; i += 5) {
            p.write(b, i, Math.min(5, b.length - i));
        }
        p.finish();
        return out;
    }

    /** Re-checks the same line shapes with Rust 7.2.4 (the recording is from the standard build). */
    @Test
    @Tag("slow")
    void lineBreaksAgreeWithRustHg() throws Exception {
        Assumptions.assumeTrue(TestHg.rustAvailable() && Files.isExecutable(Path.of("/usr/bin/gpg")), "Rust 판 hg 와 gpg 가 있어야 한다");
        List<String> diffs = new ArrayList<>();
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "lb <lb@example.test>", "ed25519", "never");
            Path keyHome = lab.newHome();
            lab.importKeys(keyHome, lab.exportPub(home, fpr));
            byte[] l0 = (lab.node0 + " 0 " + SigLab.b64(lab.detachSign(home, fpr, lab.node0, false))).getBytes(StandardCharsets.ISO_8859_1);
            byte[] l1 = (lab.node1 + " 0 " + SigLab.b64(lab.detachSign(home, fpr, lab.node1, false))).getBytes(StandardCharsets.ISO_8859_1);
            lab.hgBin = TestHg.RUST;
            for (String kind : List.of("hgsigs", "localsigs")) {
                SigFileKind k = kind.equals("hgsigs") ? SigFileKind.HGSIGS : SigFileKind.LOCALSIGS;
                for (Shape s : SHAPES) {
                    Map<String, Object> hg = hgObservation(lab, keyHome, l0, l1, kind, s);
                    List<String> valid = ((List<?>) hg.get("valid")).stream().map(String::valueOf).toList();
                    String why = compare(kind, s, ((Number) hg.get("rc")).longValue(), valid, ours(k, s));
                    if (why != null) {
                        diffs.add(kind + ":" + s.name() + " " + hg + " : " + why);
                    }
                }
            }
        }
        assertThat(diffs).as("Rust 판 hg 의 줄 나눔과 다른 경우").isEmpty();
    }

    @Test
    void lineBreaksAgreeWithRealHg() throws Exception {
        HgRecording rec = HgRecording.open("s12-readlinebreaks", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        boolean live = HgRecording.mode() != HgRecording.Mode.REPLAY;
        Assumptions.assumeTrue(!live || Files.isExecutable(Path.of("/usr/bin/gpg")), "녹화에는 gpg 가 있어야 한다");
        SigLab lab = live ? new SigLab() : null;
        List<String> diffs = new ArrayList<>();
        try {
            Path keyHome = null;
            byte[] l0 = null;
            byte[] l1 = null;
            if (lab != null) {
                Path home = lab.newHome();
                String fpr = lab.genKey(home, "lb <lb@example.test>", "ed25519", "never");
                keyHome = lab.newHome();
                lab.importKeys(keyHome, lab.exportPub(home, fpr));
                l0 = (lab.node0 + " 0 " + SigLab.b64(lab.detachSign(home, fpr, lab.node0, false))).getBytes(StandardCharsets.ISO_8859_1);
                l1 = (lab.node1 + " 0 " + SigLab.b64(lab.detachSign(home, fpr, lab.node1, false))).getBytes(StandardCharsets.ISO_8859_1);
            }
            for (String kind : List.of("hgsigs", "localsigs")) {
                SigFileKind k = kind.equals("hgsigs") ? SigFileKind.HGSIGS : SigFileKind.LOCALSIGS;
                for (Shape s : SHAPES) {
                    final Path kh = keyHome;
                    final byte[] a = l0;
                    final byte[] b = l1;
                    Map<String, Object> hg = rec.obtain(kind + ":" + s.name(), recipe(kind, s), () -> hgObservation(lab, kh, a, b, kind, s));
                    List<String> valid = Json.list(hg.get("valid")).stream().map(Json::str).toList();
                    long rc = ((Number) hg.get("rc")).longValue();
                    List<SigLine> mine = ours(k, s);
                    String why = compare(kind, s, rc, valid, mine);
                    if (why != null) {
                        diffs.add(kind + ":" + s.name() + " hg rc=" + rc + " valid=" + valid + " | ours " + mine.stream().map(x -> x.line() + ":" + x.state()).toList()
                                + " : " + why);
                    }
                }
            }
        } finally {
            if (lab != null) {
                lab.close();
            }
        }
        rec.flush(true);
        System.out.println(rec.summary());
        assertThat(diffs).as("hg 의 줄 나눔과 다른 경우").isEmpty();
        assertThat(rec.mismatches()).isEmpty();
    }

    /** Returns a reason text if they differ, otherwise null. Line shapes on which hg dies or aborts (fragments with missing columns) are an intended difference (S12 D-4), so the test only checks that this server flags those lines as bad. */
    private static String compare(String kind, Shape s, long rc, List<String> valid, List<SigLine> mine) {
        List<SigLine> ok = mine.stream().filter(x -> x.state() == State.OK).toList();
        if (rc == 0 && valid.equals(List.of("n0", "n1"))) {
            return mine.size() == 2 && ok.size() == 2 ? null : "hg 는 두 줄로 읽었는데 이 서버는 " + mine.size() + "줄";
        }
        if (rc == 0 && valid.equals(List.of("n0"))) {
            return mine.size() == 1 ? null : "hg 는 한 줄로 읽었는데 이 서버는 " + mine.size() + "줄";
        }
        // hg dies (traceback, rc=1) or aborts (rc=255): the scene where a fragment split in two leaves a line with missing columns
        boolean hasBad = mine.stream().anyMatch(x -> x.state() != State.OK);
        return hasBad || kind.equals("localsigs") ? null : "hg 는 실패했는데 이 서버는 잘못된 줄을 하나도 표시하지 않음";
    }
}
