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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.UnbundleResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S17 U5: the library's pull, bundle and unbundle exchange markers (RT-19, RT-20, RT-48, RT-50, RT-61). The peer and the expected answers come from real hg 7.2.
 */
@Tag("serial")
class ObsLibraryExchangeTest {
    private static final String EVO = "experimental.evolution=all";
    private Path work;
    private Path src;
    private String b;
    private String c;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        work = SafeFiles.newTempDir("obs-lib");
        src = work.resolve("src");
        Files.createDirectories(src);
        must(src, "init", ".");
        Files.writeString(src.resolve("f"), "1\n");
        must(src, "add", "f");
        must(src, "commit", "-m", "a", "-u", "t", "-d", "0 0");
        Files.writeString(src.resolve("g"), "1\n");
        must(src, "add", "g");
        must(src, "commit", "-m", "b", "-u", "t", "-d", "0 0");
        b = hg(src, "log", "-r", "1", "-T", "{node}");
        must(src, "update", "-r", "0");
        Files.writeString(src.resolve("h"), "1\n");
        must(src, "add", "h");
        must(src, "commit", "-m", "c", "-u", "t", "-d", "0 0");
        c = hg(src, "log", "-r", "2", "-T", "{node}");
        // publishing is turned off so that both revisions stay draft
        Files.writeString(src.resolve(".hg/hgrc"), "[phases]\npublish = false\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private static void must(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
    }

    private static String hg(Path cwd, String... args) throws Exception {
        String[] a = new String[args.length + 2];
        a[0] = "--config";
        a[1] = EVO;
        System.arraycopy(args, 0, a, 2, args.length);
        TestHg.Out o = TestHg.run(cwd, a);
        assertThat(o.rc()).as(String.join(" ", args) + "\n" + o.out()).isZero();
        return o.out().strip();
    }

    private void obsolete(String pre, String succ) throws Exception {
        must(src, "--config", EVO, "debugobsolete", pre, succ, "-u", "t", "-d", "0 0");
    }

    private Hg open(Path repo, boolean evolution, HgLimits limits) throws Exception {
        HgEnvironment.Builder eb = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1")
                .allowLocalSources(true).build());
        if (limits != null) {
            eb.limits(limits);
        }
        return Hg.open(repo, OpenOptions.defaults().environment(eb.build()).evolutionExchange(evolution));
    }

    private Path emptyRepo(String name) throws Exception {
        Path r = work.resolve(name);
        must(work, "init", r.toString());
        return r;
    }

    private static long obsSize(Path repo) throws Exception {
        Path f = repo.resolve(".hg/store/obsstore");
        return Files.exists(f) ? Files.size(f) : 0;
    }

    private String pullUrl(RemoteFixtures.HgServe serve) {
        return "http://127.0.0.1:" + serve.port + "/";
    }

    private String dstMarkers(Path repo) throws Exception {
        return hg(repo, "--config", EVO, "debugobsolete");
    }

    @Test
    void pullAppliesMarkersAndCountsThem() throws Exception { // RT-19
        Path dst = emptyRepo("dst");
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of(EVO)); Hg h = open(dst, true, null)) {
            PullResult first = h.pull().setSource(pullUrl(serve)).call();
            assertThat(first.newNodes()).hasSize(3);
            assertThat(first.obsMarkers().newMarkers()).isZero();
            obsolete(b, c);
            PullResult second = h.pull().setSource(pullUrl(serve)).call();
            assertThat(second.newNodes()).isEmpty();
            assertThat(second.obsMarkers().newMarkers()).isEqualTo(1);
            assertThat(second.obsMarkers().obsoletedChangesets()).isEqualTo(1);
            assertThat(dstMarkers(dst)).isEqualTo(dstMarkers(src)).contains(b).contains(c);
            assertThat(hg(dst, "--config", EVO, "--hidden", "log", "-r", "obsolete()", "-T", "{node}")).isEqualTo(b);
            PullResult third = h.pull().setSource(pullUrl(serve)).call();
            assertThat(third.obsMarkers().newMarkers()).isZero(); // markers that already exist are not counted
            assertThat(third.obsMarkers().obsoletedChangesets()).isZero();
        }
    }

    @Test
    void aFirstPullAlsoBringsTheMarkers() throws Exception {
        obsolete(b, c);
        Path dst = emptyRepo("dst");
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of(EVO)); Hg h = open(dst, true, null)) {
            PullResult r = h.pull().setSource(pullUrl(serve)).call();
            assertThat(r.newNodes()).hasSize(2); // b is hidden and does not come over
            assertThat(r.obsMarkers().newMarkers()).isEqualTo(1);
            assertThat(dstMarkers(dst)).contains(c);
        }
    }

    @Test
    void withTheSwitchOffNothingIsAsked() throws Exception {
        Path dst = emptyRepo("dst");
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of(EVO)); Hg h = open(dst, false, null)) {
            h.pull().setSource(pullUrl(serve)).call();
            obsolete(b, c);
            PullResult r = h.pull().setSource(pullUrl(serve)).call();
            assertThat(r.obsMarkers().newMarkers()).isZero();
            assertThat(obsSize(dst)).isZero();
            // can be turned on per call
            PullResult on = h.pull().setSource(pullUrl(serve)).setEvolutionExchange(true).call();
            assertThat(on.obsMarkers().newMarkers()).isEqualTo(1);
        }
    }

    @Test
    void theTransactionHooksSeeTheNumberOfNewMarkers() throws Exception { // RT-50
        Path dst = emptyRepo("dst");
        Path pre = work.resolve("pre.txt");
        Path post = work.resolve("post.txt");
        Files.writeString(dst.resolve(".hg/hgrc"), "[hooks]\npretxnclose.t = echo \"$HG_NEW_OBSMARKERS\" > " + pre
                + "\ntxnclose.t = echo \"$HG_NEW_OBSMARKERS\" > " + post + "\n");
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of(EVO)); Hg h = open(dst, true, null)) {
            h.pull().setSource(pullUrl(serve)).call();
            obsolete(b, c);
            Files.deleteIfExists(pre);
            Files.deleteIfExists(post);
            h.pull().setSource(pullUrl(serve)).call();
            assertThat(Files.readString(pre).strip()).isEqualTo("1");
            assertThat(Files.readString(post).strip()).isEqualTo("1");
        }
    }

    @Test
    void theRecordLimitApplies() throws Exception { // RT-61
        obsolete(b, c);
        obsolete(hg(src, "log", "-r", "0", "-T", "{node}"), c);
        Path dst = emptyRepo("dst");
        HgLimits limits = HgLimits.builder().maxObsMarkerRecords(1L).build();
        try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of(EVO)); Hg h = open(dst, true, limits)) {
            assertThatThrownBy(() -> h.pull().setSource(pullUrl(serve)).call()).isInstanceOf(HgLimitException.class);
            assertThat(obsSize(dst)).isZero();
            assertThat(hg(dst, "log", "-T", "{node}\n")).isEmpty(); // it is the same transaction, so the changeset does not come in either
        }
    }

    private Path markerBundle(String name, boolean withMarkers) throws Exception {
        Path out = work.resolve(name);
        if (withMarkers) {
            must(src, "--config", EVO, "--config", "experimental.evolution.bundle-obsmarker=true", "bundle", "--all", "-q", "-t", "none-v2", out.toString());
        } else {
            must(src, "--config", EVO, "bundle", "--all", "-q", "-t", "none-v2", out.toString());
        }
        return out;
    }

    @Test
    void unbundleFollowsTheSwitch() throws Exception { // RT-20
        obsolete(b, c);
        Path file = markerBundle("m.hg", true);
        assertThat(hg(work, "debugbundle", file.toString())).contains("obsmarkers");
        Path off = emptyRepo("off");
        try (Hg h = open(off, false, null)) {
            assertThatThrownBy(() -> h.unbundle().setSource(file).call()).isInstanceOf(HgRejectedException.class)
                    .hasMessageContaining("obsolete markers");
            assertThat(hg(off, "log", "-T", "{node}")).isEmpty();
        }
        Path on = emptyRepo("on");
        try (Hg h = open(on, true, null)) {
            UnbundleResult r = h.unbundle().setSource(file).call();
            assertThat(r.obsMarkers().newMarkers()).isEqualTo(1);
            assertThat(dstMarkers(on)).contains(c);
        }
        Path call = emptyRepo("call");
        try (Hg h = open(call, false, null)) {
            assertThat(h.unbundle().setSource(file).setEvolutionExchange(true).call().obsMarkers().newMarkers()).isEqualTo(1);
        }
    }

    @Test
    void bundleCarriesMarkersOnlyWhenAsked() throws Exception { // RT-20, RT-48
        obsolete(b, c);
        Path plain = work.resolve("plain.hg");
        Path withObs = work.resolve("obs.hg");
        Path viaSpec = work.resolve("spec.hg");
        try (Hg h = open(src, true, null)) {
            var r0 = h.bundle().setOutput(plain).setAll(true).setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2")).call();
            assertThat(r0.changesetCount()).isEqualTo(2); // the hidden b is not included (EV-11a)
            assertThat(hg(work, "debugbundle", plain.toString())).doesNotContain("obsmarkers");
            var r1 = h.bundle().setOutput(withObs).setAll(true).setObsolescence(true)
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2")).call();
            assertThat(r1.spec().asString()).isEqualTo("none-v2;obsolescence=yes");
            assertThat(hg(work, "debugbundle", withObs.toString())).contains("obsmarkers -- {} (mandatory: True)").contains(c);
            var r2 = h.bundle().setOutput(viaSpec).setAll(true).setObsolescence(false)
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;obsolescence=yes")).call();
            assertThat(r2.spec().asString()).contains("obsolescence=yes");
            assertThat(hg(work, "debugbundle", viaSpec.toString())).contains("obsmarkers");
        }
        // the file and the marker lines match those of the same scene built by hg
        assertThat(hg(work, "debugbundle", withObs.toString())).isEqualTo(hg(work, "debugbundle", markerBundle("hg.hg", true).toString()));
        // hg accepts the file the library built
        Path dst = emptyRepo("recv");
        must(dst, "--config", EVO, "unbundle", withObs.toString());
        assertThat(dstMarkers(dst)).contains(c);
    }

    @Test
    void bundleRefusesObsolescenceWhenTheSwitchIsOff() throws Exception { // RT-20; RT-22: the S05 caps, S07 obs-*, S08 fork-obs*, bundle-obs answers replay unchanged
        obsolete(b, c);
        try (Hg h = open(src, false, null)) {
            Path out = work.resolve("x.hg");
            assertThatThrownBy(() -> h.bundle().setOutput(out).setAll(true).setObsolescence(true).call())
                    .isInstanceOf(HgRejectedException.class);
            assertThat(Files.exists(out)).isFalse();
            // the attribute in a given specification is accepted as before (S08 R-62) and the file carries no markers
            var made = h.bundle().setOutput(out).setAll(true)
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;obsolescence=yes")).call();
            assertThat(made.written()).isTrue();
            assertThat(Files.exists(out)).isTrue();
        }
    }

    @Test
    void aStreamBundleOfARepositoryWithMarkersStaysRefused() throws Exception { // RT-48
        obsolete(b, c);
        try (Hg h = open(src, true, null)) {
            Path out = work.resolve("s.hg");
            assertThatThrownBy(() -> h.bundle().setOutput(out).setAll(true)
                    .setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2;stream=v2")).call())
                    .isInstanceOf(HgRejectedException.class);
            assertThat(Files.exists(out)).isFalse();
        }
    }
}
