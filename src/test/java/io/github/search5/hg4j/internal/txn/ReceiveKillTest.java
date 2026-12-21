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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.api.Hg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 받기 도중의 죽음: 실제 hg 의 push 받기(로컬 push, {@code serve --stdio})와 이 라이브러리의 pull, unbundle, SSH push 받기를
 * N 번째 파일 변경 호출에서 SIGKILL 로 죽인다. {@code journal} 이 남으면 hg 와 라이브러리의 {@code recover} 가 같고 작업 전과 같으며
 * {@code verify} 가 깨끗하고, 목록의 줄 순서를 뒤집어도 같다(S02 A-24: 파일당 한 줄이라 순서에 뜻이 없다). 받는 내용은 inline filelog 의
 * 분리 전환(있던 파일, 받는 도중 새로 생긴 파일), 긴 이름, 대문자 이름, 여러 새 파일, bookmark, phase 이동을 담는다.
 */
@Tag("serial")
class ReceiveKillTest {
    private static Path root;
    private static Path target;
    private static Path source;
    private static Path bundle;
    private static Path bundle1;

    @BeforeAll
    static void setUp() throws Exception {
        assumeThat(ProcSupport.hgAvailable() && ProcSupport.straceAvailable()).isTrue();
        root = SafeFiles.newTempDir("rk");
        target = root.resolve("target");
        source = root.resolve("source");
        bundle = root.resolve("in.hg");
        Files.createDirectories(target);
        // 대상: 개정 둘(둘째는 draft), a 는 inline 상한(128 KiB) 바로 아래의 압축되지 않는 글
        sh(target, "hg init . && head -c 100000 /dev/urandom > a && echo b > b && hg add -q && hg commit -qm one && hg phase -q -p . "
                + "&& echo b2 >> b && hg commit -qm two");
        sh(root, "hg clone -q -U target source");
        // 원본: a 를 다시 채워 분리 전환, S/New 는 작은 개정 뒤 큰 개정(받는 도중 새 filelog 의 분리), 새 파일들, 긴 이름
        sh(source, "hg up -q && head -c 100000 /dev/urandom > a && mkdir -p S Deep && echo small > S/New "
                + "&& for i in $(seq 1 12); do echo $i > Deep/F$i; done "
                + "&& echo long > Deep/" + "L".repeat(70) + "_" + "m".repeat(70)
                + " && hg add -q && hg commit -qm three && head -c 200000 /dev/urandom > S/New && echo b3 >> b "
                + "&& hg commit -qm four && hg bookmark -r . mark && hg phase -q -p tip");
        sh(source, "hg bundle -q --base 1 " + bundle);
        bundle1 = root.resolve("in1.hg");
        sh(source, "hg bundle -q -t none-v1 --base 1 " + bundle1);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (root != null) {
            SafeFiles.deleteTree(root);
        }
    }

    private static void sh(Path dir, String script) throws Exception {
        ProcessBuilder pb = ProcSupport.env(new ProcessBuilder("bash", "-c", "ulimit -v 4000000; set -e; " + script), dir);
        ProcSupport.Out o = ProcSupport.run(pb, 120);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static Path fresh(Path from, String label) throws Exception {
        Path p = root.resolve(label);
        SafeFiles.deleteTree(p);
        ProcSupport.copyTree(from, p);
        return p;
    }

    @Test
    void libraryPullKilledAtEveryMutation() throws Exception {
        sweep("libpull", repo -> ProcSupport.javaCommand(ProcSupport.Child.class, "pull", repo.toString(), source.toString()), 90);
    }

    @Test
    void libraryUnbundleKilledAtEveryMutation() throws Exception {
        sweep("libunbundle", repo -> ProcSupport.javaCommand(ProcSupport.Child.class, "unbundle", repo.toString(),
                bundle.toString()), 90);
    }

    @Test
    void librarySshPushReceiverKilledAtEveryMutation() throws Exception {
        Files.writeString(target.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n");
        try {
            sweep("libsshpush", repo -> ProcSupport.javaCommand(ProcSupport.Child.class, "sshpush", repo.toString(),
                    bundle1.toString()), 90);
        } finally {
            Files.delete(target.resolve(".hg/hgrc"));
        }
    }

    @Test
    void hgLocalPushReceiverKilledAtEveryMutation() throws Exception {
        sweep("hgpush", repo -> ProcSupport.hgCommand("-R", source.toString(), "push", "-q", "-f", "-B", "mark", repo.toString()), 90);
    }

    @Test
    void hgServeStdioReceiverKilledAtEveryMutation() throws Exception {
        Path log = root.resolve("serve.log");
        Path counting = fresh(target, "serve-count");
        assertThat(push(counting, fakeSsh(counting, log, 0)).rc()).isZero();
        int total = ProcSupport.entries(log);
        int step = Math.max(1, total / 90);
        Map<String, byte[]> before = ProcSupport.files(target);
        List<String> failures = new ArrayList<>();
        int journals = 0;
        for (int k = 1; k <= total; k += step) {
            Path r = fresh(target, "serve-k");
            push(r, fakeSsh(r, log, k));
            journals += check("hgserve@" + k + "/" + total, r, before, failures) ? 1 : 0;
        }
        System.out.println("ST1 hgserve 호출 " + total + " journal " + journals);
        assertThat(journals).isPositive();
        assertThat(failures).isEmpty();
    }

    private static Path fakeSsh(Path repo, Path log, int killAt) throws Exception {
        Path s = root.resolve("fakessh");
        String strace = String.join(" ", ProcSupport.straceCommand(log, killAt, List.of()));
        Files.writeString(s, "#!/bin/bash\nulimit -v 4000000\nexec " + strace + " " + ProcSupport.HG + " -R " + repo
                + " serve --stdio\n");
        s.toFile().setExecutable(true);
        return s;
    }

    private static ProcSupport.Out push(Path repo, Path ssh) throws Exception {
        return ProcSupport.hg(source, "push", "-q", "-f", "-B", "mark", "-e", ssh.toString(), "ssh://u@h/" + repo.getFileName());
    }

    private void sweep(String name, java.util.function.Function<Path, List<String>> command, int points) throws Exception {
        Path log = root.resolve(name + ".log");
        Path counting = fresh(target, name + "-count");
        int total = ProcSupport.countMutations(counting, log, command.apply(counting));
        int step = Math.max(1, total / points);
        Map<String, byte[]> before = ProcSupport.files(target);
        List<String> failures = new ArrayList<>();
        int journals = 0;
        for (int k = 1; k <= total; k += step) {
            Path r = fresh(target, name + "-k");
            ProcSupport.killedAt(r, log, k, command.apply(r));
            journals += check(name + "@" + k + "/" + total, r, before, failures) ? 1 : 0;
        }
        System.out.println("ST1 " + name + " 호출 " + total + " journal " + journals);
        assertThat(journals).isPositive();
        assertThat(failures).isEmpty();
    }

    private static void verify(String label, Path repo, List<String> failures) throws Exception {
        ProcSupport.Out v = ProcSupport.hg(repo, "verify", "-q");
        if (v.rc() != 0 || !v.out().isBlank()) {
            failures.add(label + ": verify " + v.out().strip());
        }
    }

    /** 죽은 뒤 저장소 하나를 판정한다. journal 이 남았으면 참. */
    private static boolean check(String label, Path r, Map<String, byte[]> before, List<String> failures) throws Exception {
        if (!Files.exists(r.resolve(".hg/store/journal"))) {
            verify(label + " journal 없음", r, failures);
            try (Hg hg = Hg.open(r, ProcSupport.options())) {
                hg.tip().call();
            }
            return false;
        }
        Path byHg = fresh(r, "rec-hg");
        Path byLib = fresh(r, "rec-lib");
        Path reversed = fresh(r, "rec-rev");
        reverseLines(reversed.resolve(".hg/store/journal"), 0);
        reverseLines(reversed.resolve(".hg/store/journal.backupfiles"), 1);
        Path reversedHg = fresh(reversed, "rec-revhg");
        for (Path x : List.of(byHg, reversedHg)) {
            ProcSupport.Out o = ProcSupport.hg(x, "recover");
            if (o.rc() != 0) {
                failures.add(label + ": hg recover " + x.getFileName() + " " + o.out().strip());
            }
        }
        for (Path x : List.of(byLib, reversed)) {
            try (Hg hg = Hg.open(x, ProcSupport.options())) {
                hg.recover().call();
            } catch (Exception e) {
                failures.add(label + ": 라이브러리 recover " + x.getFileName() + " " + e);
            }
        }
        for (Path x : List.of(byHg, byLib, reversed, reversedHg)) {
            Map<String, byte[]> after = ProcSupport.files(x);
            if (x.equals(byHg) || x.equals(reversedHg)) {
                after.keySet().removeIf(k -> k.startsWith("pull-recv-") || k.startsWith("push-recv-")); // hg 는 우리 받기 임시 파일을 모른다(A-46 의 임시 파일)
            }
            String d = ProcSupport.diff(before, after);
            if (d != null) {
                failures.add(label + ": " + x.getFileName() + " 가 작업 전과 다름 " + d);
            }
            verify(label + " " + x.getFileName(), x, failures);
        }
        // 되돌린 저장소에 두 쪽이 다시 받는다
        try (Hg hg = Hg.open(byHg, ProcSupport.localPullOptions())) {
            hg.pull().setSource(source.toString()).call();
        } catch (Exception e) {
            failures.add(label + ": hg recover 뒤 라이브러리 pull " + e);
        }
        ProcSupport.Out p = ProcSupport.hg(byLib, "pull", "-q", source.toString());
        if (p.rc() != 0) {
            failures.add(label + ": 라이브러리 recover 뒤 hg pull " + p.out().strip());
        }
        verify(label + " 다시 받기 hg 쪽", byHg, failures);
        verify(label + " 다시 받기 lib 쪽", byLib, failures);
        return true;
    }

    private static void reverseLines(Path f, int header) throws Exception {
        if (!Files.exists(f)) {
            return;
        }
        String text = new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1);
        List<String> lines = new ArrayList<>();
        int from = 0;
        for (int to; (to = text.indexOf('\n', from)) >= 0; from = to + 1) {
            lines.add(text.substring(from, to + 1));
        }
        if (lines.size() > header) {
            Collections.reverse(lines.subList(header, lines.size()));
        }
        // 덜 쓰인 끝 줄은 끝에 그대로 둔다
        Files.write(f, (String.join("", lines) + text.substring(from)).getBytes(StandardCharsets.ISO_8859_1));
    }
}
