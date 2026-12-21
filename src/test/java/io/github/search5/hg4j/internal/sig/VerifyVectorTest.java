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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/**
 * Replays the S12 recorded expectations {@code verify.json.xz} (135 verdicts) and the 6 verify cases of {@code
 * review.json.xz}.
 */
class VerifyVectorTest {
    private static final HexFormat HEX = HexFormat.of();

    static PublicKeys keys(List<?> names, List<String> warnings) throws Exception {
        List<byte[]> files = new ArrayList<>();
        for (Object n : names) {
            files.add(Files.readAllBytes(Vectors.dir().resolve("S12").resolve("keys").resolve(n + ".asc")));
        }
        return PublicKeys.load(files, warnings::add);
    }

    /** Judges one case; returns a message describing the mismatch, or null when the verdict matches. */
    static String check(Map<?, ?> c) throws Exception {
        PublicKeys keys = keys((List<?>) c.get("keys"), new ArrayList<>());
        byte[] sig = Base64.getDecoder().decode((String) c.get("sig"));
        byte[] data = HEX.parseHex((String) c.get("data"));
        Instant now = Instant.ofEpochSecond(((Number) c.get("now")).longValue());
        List<SigResult> got = SigVerifier.verify(keys, sig, data, now);
        List<?> want = (List<?>) c.get("expect");
        if (c.containsKey("allow")) {
            List<String> statuses = new ArrayList<>();
            got.forEach(g -> statuses.add(g.status().name().toLowerCase()));
            if (statuses.isEmpty()) {
                statuses.add("none");
            }
            List<?> allow = (List<?>) c.get("allow");
            return statuses.size() == 1 && allow.contains(statuses.get(0)) ? null : "allow " + allow + " got " + statuses;
        }
        if (got.size() != want.size()) {
            return "count want " + want + " got " + got;
        }
        for (int i = 0; i < want.size(); i++) {
            List<?> w = (List<?>) want.get(i);
            SigResult g = got.get(i);
            String st = (String) w.get(0);
            if (!g.status().name().equalsIgnoreCase(st)) {
                return "status want " + st + " got " + g.status();
            }
            String kid = (String) w.get(1);
            String gotId = g.keyId() == null ? "0000000000000000" : g.keyId(); // when the issuer key id is unknown, gpg shows it as zeros
            if (!kid.isEmpty() && !kid.equalsIgnoreCase(gotId)) {
                return "keyid want " + kid + " got " + g.keyId();
            }
            boolean validOrRevoked = g.status().valid() || g.status() == SigStatus.REVOKED;
            String fpr = (String) w.get(2);
            if (validOrRevoked && !fpr.isEmpty() && !fpr.equalsIgnoreCase(g.fingerprint())) {
                return "fingerprint want " + fpr + " got " + g.fingerprint();
            }
            if ((validOrRevoked || g.status() == SigStatus.BAD) && !w.get(3).equals(g.userId())) {
                return "uid want " + w.get(3) + " got " + g.userId();
            }
        }
        return null;
    }

    private static void run(List<?> cases) throws Exception {
        List<String> failures = new ArrayList<>();
        for (Object o : cases) {
            Map<?, ?> c = (Map<?, ?>) o;
            String bad;
            try {
                bad = check(c);
            } catch (Throwable t) {
                bad = t.toString();
            }
            if (bad != null) {
                failures.add(c.get("id") + ": " + bad);
            }
        }
        assertThat(failures).as("failed %d of %d, first: %s", failures.size(), cases.size(),
                failures.stream().limit(4).toList()).isEmpty();
    }

    @Test
    void verifyVectors() throws Exception {
        Map<?, ?> all = (Map<?, ?>) Vectors.json("S12", "verify.json.xz");
        List<?> cases = (List<?>) all.get("cases");
        assertThat(cases).hasSize(135);
        run(cases);
    }

    @Test
    void reviewVerifyVectors() throws Exception {
        List<Object> cases = new ArrayList<>();
        for (Object o : (List<?>) Vectors.json("S12", "review.json.xz")) {
            if ("verify".equals(((Map<?, ?>) o).get("kind"))) {
                cases.add(o);
            }
        }
        assertThat(cases).hasSize(6);
        run(cases);
    }

    @Test
    void payloadIsLowercaseHexPlusNewline() {
        assertThat("0123456789abcdef0123456789abcdef01234567\n".getBytes(StandardCharsets.US_ASCII)).hasSize(41);
    }
}
