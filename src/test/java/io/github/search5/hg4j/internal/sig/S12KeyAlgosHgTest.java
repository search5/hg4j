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
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * S12 V-6, V-7, D-15, R3b3-30, R3b3-32: compares keys of several algorithms made by gpg (including Ed448 and v5), the expiry boundaries and user id selection against real gpg and hg.
 * There is no expected answer, so hg's result is taken as correct, and v5 keys and Ed448 are treated as valid per D-15.
 */
@Tag("serial")
class S12KeyAlgosHgTest {
    private static boolean tools() {
        return TestHg.available() && Files.isExecutable(Path.of("/usr/bin/gpg"));
    }

    @Test
    void algorithmsAgainstGpgAndHg() throws Exception {
        assumeThat(tools()).isTrue();
        try (SigLab lab = new SigLab()) {
            Map<String, String[]> algos = new LinkedHashMap<>();
            algos.put("ed25519", new String[] {"ed25519"});
            algos.put("rsa1024", new String[] {"rsa1024"});
            algos.put("rsa2048", new String[] {"rsa2048"});
            algos.put("dsa1024", new String[] {"dsa1024"});
            algos.put("nistp256", new String[] {"nistp256"});
            algos.put("secp256k1", new String[] {"secp256k1"});
            algos.put("brainpoolP384r1", new String[] {"brainpoolP384r1"});
            algos.put("brainpoolP512r1", new String[] {"brainpoolP512r1"});
            algos.put("ed448(v5 key)", new String[] {"ed448", "--compliance=gnupg"});
            algos.put("ed25519 v5 key", new String[] {"ed25519/v5", "--compliance=gnupg"});
            List<String> report = new ArrayList<>();
            for (var e : algos.entrySet()) {
                Path home = lab.newHome();
                String uid = e.getKey().replaceAll("[^a-z0-9]", "") + " <a@example.test>";
                String[] spec = e.getValue();
                String[] extra = spec.length > 1 ? new String[] {spec[1]} : new String[0];
                String fpr;
                try {
                    fpr = lab.genKey(home, uid, spec[0], "never", extra);
                } catch (IllegalStateException ex) {
                    report.add(e.getKey() + ": gpg 가 키를 만들지 못함 " + ex.getMessage().strip());
                    continue;
                }
                byte[] pub = lab.exportPub(home, fpr);
                byte[] sig = lab.detachSign(home, fpr, lab.node0, false, extra);
                Path r = lab.newRepo("a" + report.size());
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(sig) + "\n");
                var hg = lab.hgSigs(r, home);
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of(pub));
                boolean v5 = fpr.length() == 64;
                // Real gpg and hg treat signatures by v5 keys (including Ed448) as valid, and so does this library (D-15);
                // v5 keys are not reported as UNSUPPORTED.
                assertThat(hg.valid()).as(e.getKey() + " hg").isEqualTo(1);
                assertThat(mine).as(e.getKey()).hasSize(1);
                assertThat(mine.get(0).status().name()).as(e.getKey()).isEqualTo("GOOD");
                if (v5) { // a text-mode signature by a v5 key (type 0x01, hashed with line endings converted to CRLF) gets the same verdict
                    String[] textExtra = java.util.stream.Stream.concat(java.util.Arrays.stream(extra), java.util.stream.Stream.of("--textmode"))
                            .toArray(String[]::new);
                    byte[] tsig = lab.detachSign(home, fpr, lab.node0, false, textExtra);
                    Path tr = lab.newRepo("t" + report.size());
                    lab.writeLocal(tr, lab.node0 + " 0 " + SigLab.b64(tsig) + "\n");
                    assertThat(lab.hgSigs(tr, home).valid()).as(e.getKey() + " text hg").isEqualTo(1);
                    List<SignatureEntry> tm = lab.lib(tr, Instant.now(), List.of(pub));
                    assertThat(tm.stream().map(x -> x.status().name()).toList()).as(e.getKey() + " text").containsExactly("GOOD");
                }
                report.add(String.format("%-18s fpr=%d hg valid=%d | lib %s", e.getKey(), fpr.length(), hg.valid(),
                        mine.stream().map(x -> x.status().name()).toList()));
            }
            byte[] text = (lab.node0 + "\n").getBytes(StandardCharsets.US_ASCII);
            for (int kv : new int[] {4, 6}) {
                var f = KeyForge.nativeEd25519(kv, "nat" + kv + " <n@example.test>");
                byte[] sig = KeyForge.signNative(f, text);
                Path home = lab.newHome();
                lab.importKeys(home, f.pub());
                Path r = lab.newRepo("n" + kv);
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(sig) + "\n");
                var hg = lab.hgSigs(r, home);
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of(f.pub()));
                assertThat(hg.valid()).as("native " + kv + " hg").isZero();
                assertThat(mine).hasSize(1);
                assertThat(mine.get(0).status()).as("native " + kv).isEqualTo(SignatureEntry.Status.UNSUPPORTED);
                report.add(String.format("native-ed25519 keyver=%d hg valid=%d | lib %s", kv, hg.valid(),
                        mine.stream().map(x -> x.status().name()).toList()));
            }
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-algos.txt"), String.join("\n", report) + "\n");
            assertThat(report).isNotEmpty();
        }
    }

    private static String hgStatus(SigLab.HgSigs hg) {
        if (hg.valid() == 0) {
            return "INVALID";
        }
        if (hg.out().contains("This key has expired")) {
            return "KEY_EXPIRED";
        }
        if (hg.out().contains("Signature has expired")) {
            return "SIG_EXPIRED";
        }
        return "GOOD";
    }

    /** R3b3-30: boundaries of expiry and the verdict time (a key is valid through its expiry second, a signature expires from its expiry second, and a now before key creation is not accepted). */
    @Test
    void expiryBoundariesAgainstGpgAndHg() throws Exception {
        assumeThat(tools()).isTrue();
        try (SigLab lab = new SigLab()) {
            long t0 = Instant.now().getEpochSecond() - 100000;
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "bound <bound@example.test>", "ed25519", "seconds=1000", "--faked-system-time", t0 + "!");
            byte[] pub = lab.exportPub(home, fpr);
            byte[] keySig = lab.detachSign(home, fpr, lab.node0, false, "--faked-system-time", (t0 + 100) + "!");
            byte[] sigExp = lab.detachSign(home, fpr, lab.node0, false, "--faked-system-time", (t0 + 100) + "!", "--default-sig-expire",
                    "seconds=300");
            Path wrapper = lab.root.resolve("gpgfake");
            Files.writeString(wrapper, "#!/bin/sh\nexec gpg --faked-system-time \"$HG4J_FAKE!\" \"$@\"\n");
            Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"));
            Path r = lab.newRepo("b");
            List<String> report = new ArrayList<>();
            long[] deltas = {-10, -1, 0, 1, 99, 100, 101, 399, 400, 401, 999, 1000, 1001, 2000};
            for (var named : Map.of("keyexp", keySig, "sigexp", sigExp).entrySet()) {
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(named.getValue()) + "\n");
                for (long d : deltas) {
                    var hg = lab.hgSigs(r, home, Map.of("HG4J_FAKE", Long.toString(t0 + d)), "--config", "gpg.cmd=" + wrapper);
                    List<SignatureEntry> mine = lab.lib(r, Instant.ofEpochSecond(t0 + d), List.of(pub));
                    String want = hgStatus(hg);
                    String got = mine.get(0).status().isValid() ? mine.get(0).status().name() : "INVALID";
                    report.add(String.format("%s now=T0%+d hg=%s lib=%s", named.getKey(), d, want, mine.get(0).status()));
                    assertThat(got).as(named.getKey() + " now=T0" + d).isEqualTo(want);
                }
            }
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-expiry.txt"), String.join("\n", report) + "\n");
        }
    }

    /** R3b3-32: compares primary user id selection (several ids, the primary flag, a revoked uid) with the uid gpg shows to hg. */
    @Test
    void primaryUserIdSelectionAgainstGpgAndHg() throws Exception {
        assumeThat(tools()).isTrue();
        try (SigLab lab = new SigLab()) {
            List<String> report = new ArrayList<>();
            for (String scenario : new String[] {"single", "two-default", "three-set-primary-first", "three-set-primary-middle",
                    "revoke-first", "revoke-primary", "revoke-all-but-one", "revoke-all", "add-after-primary", "korean", "percent-and-space"}) {
                Path home = lab.newHome();
                String first = scenario.equals("korean") ? "한글 이름 <ko@example.test>"
                        : scenario.equals("percent-and-space") ? "100% sure  x <p@example.test>" : "first <f@example.test>";
                String fpr = lab.genKey(home, first, "ed25519", "never");
                switch (scenario) {
                    case "two-default" -> lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                    case "three-set-primary-first" -> {
                        lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-add-uid", fpr, "third <t@example.test>");
                        lab.gpg(home, null, "--quick-set-primary-uid", fpr, first);
                    }
                    case "three-set-primary-middle" -> {
                        lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-add-uid", fpr, "third <t@example.test>");
                        lab.gpg(home, null, "--quick-set-primary-uid", fpr, "second <s@example.test>");
                    }
                    case "revoke-first" -> {
                        lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-revoke-uid", fpr, first);
                    }
                    case "revoke-primary" -> {
                        lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-add-uid", fpr, "third <t@example.test>");
                        lab.gpg(home, null, "--quick-set-primary-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-revoke-uid", fpr, "second <s@example.test>");
                    }
                    case "revoke-all-but-one" -> {
                        lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-add-uid", fpr, "third <t@example.test>");
                        lab.gpg(home, null, "--quick-revoke-uid", fpr, first);
                        lab.gpg(home, null, "--quick-revoke-uid", fpr, "second <s@example.test>");
                    }
                    case "revoke-all" -> {
                        lab.gpg(home, null, "--quick-add-uid", fpr, "second <s@example.test>");
                        lab.gpg(home, null, "--quick-revoke-uid", fpr, first);
                        lab.gpg(home, null, "--quick-revoke-uid", fpr, "second <s@example.test>");
                    }
                    case "add-after-primary" -> {
                        lab.gpg(home, null, "--quick-set-primary-uid", fpr, first);
                        lab.gpg(home, null, "--quick-add-uid", fpr, "later <l@example.test>");
                    }
                    default -> { }
                }
                byte[] pub = lab.exportPub(home, fpr);
                byte[] sig = lab.detachSign(home, fpr, lab.node0, false);
                Path r = lab.newRepo("u" + report.size());
                lab.writeLocal(r, lab.node0 + " 0 " + SigLab.b64(sig) + "\n");
                var hg = lab.hgSigs(r, home);
                String shown = hg.out().lines().filter(l -> l.matches(".* +\\d+:[0-9a-f]{40}")).findFirst()
                        .map(l -> l.replaceAll(" +\\d+:[0-9a-f]{40}$", "")).orElse("");
                List<SignatureEntry> mine = lab.lib(r, Instant.now(), List.of(pub));
                report.add(String.format("%-26s hg shows [%s] | lib [%s] %s", scenario, shown, mine.get(0).userId(), mine.get(0).status()));
                String hgUid = shown.strip().replace("%25", "%");
                assertThat(mine.get(0).userId()).as(scenario).isEqualTo(hgUid);
            }
            Files.writeString(Path.of(System.getProperty("user.dir"), "build", "s12-uids.txt"), String.join("\n", report) + "\n");
        }
    }
}
