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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S12 읽기 규칙의 빈틈(R3b3-26, 27, C1): secret 대상 줄, 서명 0개인 줄의 두 층, 한 줄의 여러 문제 우선순위. 실제 hg 의 반응과 견준다. */
class S12ReadRulesTest {
    private static final String GARBAGE = SigLab.b64(new byte[] {1, 2, 3, 4});

    @Test
    void secretTargetLineLooksLikeAnUnknownNodeAndOnlyShowsWithSecretIncluded() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("s");
            lab.hgOut(r, null, "phase", "--secret", "--force", "-r", "1");
            String absent = "0".repeat(39) + "1";
            lab.writeLocal(r, lab.node1 + " 0 " + GARBAGE + "\n" + absent + " 0 " + GARBAGE + "\n" + lab.node0 + " 0 " + GARBAGE + "\n");
            List<SignatureEntry> plain = lab.lib(r, Instant.now(), List.of());
            assertThat(plain).hasSize(3);
            // secret 대상 줄은 저장소에 없는 node 의 줄과 필드까지 같다(존재가 새지 않는다; R-10, D-16)
            SignatureEntry secretLine = plain.get(0);
            SignatureEntry absentLine = plain.get(1);
            assertThat(secretLine.status()).isEqualTo(SignatureEntry.Status.UNKNOWN_NODE);
            assertThat(secretLine.targetRevision()).isEqualTo(absentLine.targetRevision()).isEqualTo(-1);
            assertThat(secretLine.status()).isEqualTo(absentLine.status());
            assertThat(secretLine.keyId()).isEqualTo(absentLine.keyId());
            assertThat(secretLine.userId()).isEqualTo(absentLine.userId());
            assertThat(secretLine.signature()).isEqualTo(absentLine.signature());
            assertThat(plain.get(2).status()).isNotEqualTo(SignatureEntry.Status.UNKNOWN_NODE);
            // secret 포함이면 대상이 보이고(서명이 쓰레기라 BAD_LINE) 더는 모르는 node 가 아니다
            List<SignatureEntry> withSecret = lab.lib(r, Instant.now(), List.of(), true);
            assertThat(withSecret.get(0).status()).isEqualTo(SignatureEntry.Status.BAD_LINE);
            assertThat(withSecret.get(0).targetRevision()).isEqualTo(1);
            // node 직접 지정은 secret 포함이 아니다: 서명이 있든 없든 UNKNOWN
            try (Hg hg = Hg.open(r)) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> hg.signatures().setTarget(NodeId.fromHex(lab.node1)).call())
                        .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            }
        }
    }

    @Test
    void lineWithoutAnySignatureIsOkInTheLineQueryAndBadLineInTheEntries() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("c1");
            lab.writeLocal(r, lab.node0 + " 0 " + GARBAGE + "\n" + lab.node0 + " 0 \n");
            // R-12(순수 줄 해석): 서명 바이트가 서명 packet 이 아니어도 정상 항목, 빈 서명 칸만 EMPTY_SIGNATURE
            List<SigLine> lines = new ArrayList<>();
            SigLineParser p = new SigLineParser(SigFileKind.LOCALSIGS, lines::add);
            byte[] raw = (lab.node0 + " 0 " + GARBAGE + "\n" + lab.node0 + " 0 \n").getBytes(StandardCharsets.US_ASCII);
            p.write(raw, 0, raw.length);
            p.finish();
            assertThat(lines).extracting(SigLine::state).containsExactly(SigLine.State.OK, SigLine.State.EMPTY_SIGNATURE);
            // 항목 질의(판정까지 하는 쪽): 서명 0개이면 두 줄 모두 BAD_LINE 한 항목, hg 는 둘 다 조용히 지나감
            List<SignatureEntry> entries = lab.lib(r, Instant.now(), List.of());
            assertThat(entries).extracting(SignatureEntry::status).containsExactly(SignatureEntry.Status.BAD_LINE,
                    SignatureEntry.Status.BAD_LINE);
            var hg = lab.hgSigs(r, null);
            assertThat(hg.rc()).isZero();
            assertThat(hg.valid()).isZero();
        }
    }

    @Test
    void lineWithSeveralProblemsReportsTheFirstOfTheDocumentedOrder() /* 칸 부족, node 칸 형식, 모르는 node, 감춰진 node, 판, base64, 서명 없음: hg 7.2 가 알리는 순서(OBS-C3) */ throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            String absent = "0".repeat(39) + "1";
            String ok = lab.node0;
            // 줄, 기대하는 우리 상태(앞의 문제부터), 실제 hg 의 반응
            Object[][] cases = {
                {"two-fields-and-bad-node", "zzz 0", SignatureEntry.Status.BAD_LINE},
                {"bad-node-and-bad-version", "zzz 7 " + GARBAGE, SignatureEntry.Status.BAD_LINE},
                {"bad-version-and-bad-base64", ok + " 7 ***$", SignatureEntry.Status.UNKNOWN_VERSION},
                {"bad-version-and-unknown-node", absent + " 7 " + GARBAGE, SignatureEntry.Status.UNKNOWN_NODE},
                {"bad-base64-and-unknown-node", absent + " 0 A", SignatureEntry.Status.UNKNOWN_NODE},
                {"unknown-node-and-garbage-sig", absent + " 0 " + GARBAGE, SignatureEntry.Status.UNKNOWN_NODE},
                {"upper-unknown-node", absent.toUpperCase() + " 0 " + GARBAGE, SignatureEntry.Status.UNKNOWN_NODE},
                {"two-spaces-and-unknown-node", absent + "  0 " + GARBAGE, SignatureEntry.Status.UNKNOWN_NODE},
            };
            List<String> report = new ArrayList<>();
            for (Object[] c : cases) {
                Path r = lab.newRepo("m" + report.size());
                lab.writeLocal(r, c[1] + "\n");
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of());
                var hg = lab.hgSigs(r, null);
                String hgSays = hg.rc() == 0 ? "silent" : hg.out().lines().filter(l -> l.startsWith("abort") || l.contains("Error")).findFirst().orElse("crash");
                report.add(c[0] + " lib=" + mine.get(0).status() + " hg=" + hgSays);
                assertThat(mine).as(c[0].toString()).hasSize(1);
                assertThat(mine.get(0).status()).as(c[0].toString()).isEqualTo(c[2]);
            }
            java.nio.file.Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-priority.txt"), String.join("\n", report) + "\n");
        }
    }

    /** R3b3-29: sigcheck 의 대상. 영 node 는 hg 도 빈 결과(null 개정), 저장소에 없는 node 는 UNKNOWN 오류(hg: unknown revision). */
    @Test
    void targetOfASingleCheck() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("t");
            assertThat(lab.hgOut(r, null, "sigcheck", "000000000000", "--config", "extensions.gpg=")).contains("no valid signature for 000000000000");
            assertThat(lab.hgOut(r, null, "sigcheck", "0".repeat(39) + "1")).contains("unknown revision");
            lab.writeLocal(r, "0".repeat(40) + " 0 " + GARBAGE + "\n");
            try (Hg hg = Hg.open(r)) {
                try (var c = hg.signatures().setKeys(List.of()).setTarget(NodeId.zero()).call()) {
                    assertThat(c.iterator().hasNext()).isFalse();
                }
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> hg.signatures().setTarget(NodeId.fromHex("0".repeat(39) + "1")).call())
                        .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            }
        }
    }

    /** R3b2-31: .hg/localsigs 가 폴더이거나 읽을 수 없을 때(hg 는 오류로 끝난다): 예외 종류를 고정한다. */
    @Test
    void localsigsThatIsAFolderFailsAsARepositoryError() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path r = lab.newRepo("f");
            java.nio.file.Files.createDirectory(r.resolve(".hg/localsigs"));
            Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> lab.lib(r, Instant.now(), List.of()));
            // 읽는 도중의 입출력 오류는 커서의 오류로 알린다(저장소 상태가 아니라 환경의 문제; 다른 서명 읽기 오류와 같다)
            assertThat(t).isInstanceOf(io.github.search5.hg4j.errors.HgCursorException.class);
        }
    }
}
