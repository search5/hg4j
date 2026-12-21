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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.internal.sig.PublicKeys;
import io.github.search5.hg4j.internal.sig.SigResult;
import io.github.search5.hg4j.internal.sig.SigVerifier;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import io.github.search5.hg4j.spi.HgEvent;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Public S12 API: {@code Signatures.parse}, {@code hg.signatures()} and {@code hg.sigLinesAt()}. */
class S12PublicReadApiTest {
    private static final Instant NOW = Instant.ofEpochSecond(1780272000);
    private static final String N = "0123456789abcdef0123456789abcdef01234567";

    private static List<byte[]> keys(String... names) throws Exception {
        List<byte[]> out = new ArrayList<>();
        for (String n : names) {
            out.add(Files.readAllBytes(Vectors.dir().resolve("S12").resolve("keys").resolve(n + ".asc")));
        }
        return out;
    }

    private static final String[] ALL = {"ed25519", "rsa3072", "p256", "uids", "subed", "expkey", "revcomp", "revsuper"};

    private static <T> List<T> drain(HgCursor<T> c) {
        List<T> out = new ArrayList<>();
        try (c) {
            for (T t : c) {
                out.add(t);
            }
        }
        return out;
    }

    private static NodeId node(String hex) {
        return NodeId.fromHex(hex);
    }

    @Test
    void parseBytesAndStreamGiveTheSameLines() throws Exception {
        String text = N + " 0 AQID\r\n\r\nbad line\n" + N + " 1 AQID\n";
        List<SigLine> a = Signatures.parse(text.getBytes(StandardCharsets.ISO_8859_1), SigFileKind.HGSIGS);
        assertThat(a).extracting(SigLine::state).containsExactly(SigLine.State.OK, SigLine.State.TOO_FEW_FIELDS,
                SigLine.State.UNKNOWN_VERSION);
        assertThat(a).extracting(SigLine::line).containsExactly(1, 2, 3);
        List<SigLine> b = drain(Signatures.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.ISO_8859_1)),
                SigFileKind.HGSIGS));
        assertThat(b).usingRecursiveComparison().isEqualTo(a);
        assertThat(Signatures.parse(new byte[0], SigFileKind.LOCALSIGS)).isEmpty();
    }

    @Test
    void validListingMatchesHg() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("heads");
        try (Hg hg = Hg.open(root.resolve("heads"))) {
            List<SignatureEntry> v = drain(hg.signatures().setKeys(keys(ALL)).setNow(NOW).call());
            assertThat(v).hasSize(3);
            assertThat(v).extracting(SignatureEntry::userId).containsExactly("rsa3072 key <rsa3072@example.test>",
                    v.get(1).userId(), v.get(2).userId());
            assertThat(v.get(0).targetRevision()).isEqualTo(1);
            assertThat(v).allSatisfy(e -> {
                // the signed text is 41 bytes ("<node>\n") and the signing time precedes the evaluation time
                assertThat(e.signingText()).hasSize(41);
                assertThat(e.signedAt()).isNotNull().isBefore(NOW);
            });
            assertThat(v).allSatisfy(e -> assertThat(e.status().isValid()).isTrue());
            List<SignatureEntry> one = drain(hg.signatures().setKeys(keys(ALL)).setNow(NOW)
                    .setTarget(node("ff96a10a0e79c4cd30e34b081d023e90758c3511")).call());
            assertThat(one).hasSize(2);
            // without keys every entry in the full listing is UNKNOWN_KEY and the valid listing is empty
            assertThat(drain(hg.signatures().setNow(NOW).call())).isEmpty();
            List<SignatureEntry> all = drain(hg.signatures().setNow(NOW)
                    .setListing(SignaturesCommand.Listing.ALL_ENTRIES).call());
            assertThat(all).extracting(SignatureEntry::status).containsOnly(SignatureEntry.Status.UNKNOWN_KEY);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void secretScopeAndDirectTarget() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("secret-head");
        try (Hg hg = Hg.open(root.resolve("secret-head"))) {
            assertThat(drain(hg.signatures().setKeys(keys(ALL)).setNow(NOW).call())).hasSize(2);
            assertThat(drain(hg.includingSecret().signatures().setKeys(keys(ALL)).setNow(NOW).call())).hasSize(3);
            String secretNode = HexFormat.of().formatHex(secretNodeOf(hg));
            assertThatThrownBy(() -> hg.signatures().setKeys(keys(ALL)).setNow(NOW).setTarget(node(secretNode)).call())
                    .isInstanceOf(HgLookupException.class)
                    .satisfies(e -> assertThat(((HgLookupException) e).kind()).isEqualTo(HgErrorKind.UNKNOWN));
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    private static byte[] secretNodeOf(Hg hg) throws Exception {
        // revision 5 is secret (a secret head that carries .hgsigs)
        return hg.includingSecret().resolve().setSelector(new RevisionSelector.Rev(5)).call().toBytes();
    }

    @Test
    void brokenKeyRaisesWarningEventButCallSucceeds() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("heads");
        List<HgEvent> events = new ArrayList<>();
        HgEnvironment env = HgEnvironment.builder().eventListener(events::add).build();
        try (Hg hg = Hg.open(root.resolve("heads"), OpenOptions.defaults().environment(env))) {
            List<byte[]> ks = new ArrayList<>(keys(ALL));
            ks.add(new byte[] {9, 9, 9});
            assertThat(drain(hg.signatures().setKeys(ks).setNow(NOW).call())).hasSize(3);
            assertThat(events).anyMatch(e -> e.kind() == HgEvent.Kind.WARNING);
            assertThatThrownBy(() -> hg.signatures().setKeys(null)).isInstanceOf(IllegalArgumentException.class);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void sigLinesAtReadsOneRevisionAndFeedsAnExternalVerifier() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("dropped", "nosigs", "x-version");
        try {
            try (Hg hg = Hg.open(root.resolve("dropped"))) {
                // .hgsigs at revision 2 has five lines (blank lines are not numbered) and revision 3 rewrote it to a single line
                List<SigLine> at2 = drain(hg.sigLinesAt().setRevision(new RevisionSelector.Rev(2)).call());
                List<SigLine> at3 = drain(hg.sigLinesAt().setRevision(new RevisionSelector.Rev(3)).call());
                assertThat(at2).extracting(SigLine::line).containsExactly(1, 2, 3, 4, 5);
                assertThat(at3).hasSize(1);
                assertThat(drain(hg.sigLinesAt().setRevision(new RevisionSelector.Rev(1)).call())).isEmpty();
                assertThat(at2).extracting(SigLine::nodeField).contains("7dff41e292acfb2f75a060d8fdb6c61ca9d9897b");
                // R-1 is evaluated at the heads, so signatures on a removed line are not listed (unlike R-11)
                assertThat(drain(hg.signatures().setKeys(keys(ALL)).setNow(NOW)
                        .setTarget(node("7dff41e292acfb2f75a060d8fdb6c61ca9d9897b")).call())).isEmpty();
                // R-11(5): the signed text is 41 bytes and the BouncyCastle verdict matches the one from R-8
                SigLine first = at2.get(0);
                assertThat(first.signingText()).hasSize(41);
                PublicKeys pk = PublicKeys.load(keys(ALL), w -> { });
                List<SigResult> r = SigVerifier.verify(pk, first.signature(), first.signingText(), NOW);
                assertThat(r).isNotEmpty();
                assertThat(r.get(0).status().valid()).isTrue();
            }
            try (Hg hg = Hg.open(root.resolve("nosigs"))) {
                assertThat(drain(hg.sigLinesAt().setRevision(new RevisionSelector.Tip()).call())).isEmpty();
            }
            try (Hg hg = Hg.open(root.resolve("x-version"))) {
                List<SigLine> l = drain(hg.sigLinesAt().setRevision(new RevisionSelector.Tip()).call());
                assertThat(l).extracting(SigLine::state).contains(SigLine.State.UNKNOWN_VERSION, SigLine.State.OK);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void sigLinesAtRefusesSecretUnlessIncluded() throws Exception {
        RepoBundle bundle = Vectors.bundle("S12", "repos.tar.xz");
        Path root = bundle.freshCopy("secret-head");
        try (Hg hg = Hg.open(root.resolve("secret-head"))) {
            NodeId secret = NodeId.fromBytes(secretNodeOf(hg));
            assertThatThrownBy(() -> hg.sigLinesAt().setRevision(new RevisionSelector.Node(secret)).call())
                    .isInstanceOf(HgLookupException.class);
            List<SigLine> l = drain(hg.includingSecret().sigLinesAt().setRevision(new RevisionSelector.Node(secret)).call());
            assertThat(l).isNotEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
