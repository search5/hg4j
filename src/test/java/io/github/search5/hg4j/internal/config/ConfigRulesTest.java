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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Config rules that have no reference answers (implementation tests): C-2, C-3, C-5, C-7, C-15, C-20 and C-24 to C-24c. */
class ConfigRulesTest {
    private Path d;

    @BeforeEach
    void setUp() throws IOException {
        d = SafeFiles.newTempDir("rules");
        Files.createDirectories(d.resolve("repo/.hg"));
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(d);
    }

    private Path write(String rel, String text) throws IOException {
        Path p = d.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    private ConfigSet load(Map<String, String> env) throws IOException {
        return ConfigLoader.load(env, d.resolve("repo")).config();
    }

    @Test
    void 잠금_대기는_ui_timeout_과_응용_한도_가운데_작은_값이고_음수는_무한이다() throws Exception {
        write("repo/.hg/hgrc", "[ui]\ntimeout = 30\n");
        ServerSettings s = new ServerSettings(load(Map.of("HGRCPATH", "")));
        assertThat(s.lockWaitMillis(null)).isEqualTo(30_000);
        assertThat(s.lockWaitMillis(java.time.Duration.ofSeconds(5))).isEqualTo(5_000);
        assertThat(s.lockWaitMillis(java.time.Duration.ofSeconds(90))).isEqualTo(30_000);
        assertThat(s.lockWaitMillis(java.time.Duration.ZERO)).isZero();
        write("repo/.hg/hgrc", "[ui]\ntimeout = -1\n");
        ServerSettings inf = new ServerSettings(load(Map.of("HGRCPATH", "")));
        assertThat(inf.lockWaitMillis(null)).isNegative();
        assertThat(inf.lockWaitMillis(java.time.Duration.ofSeconds(5))).isEqualTo(5_000);
    }

    @Test
    void C15_자기_자신과_두_파일_고리_포함은_거절한다() throws IOException {
        write("repo/.hg/hgrc", "[a]\n%include hgrc\n");
        assertThatThrownBy(() -> load(Map.of("HGRCPATH", "")))
                .isInstanceOfSatisfying(RepoFormatException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
        write("repo/.hg/hgrc", "%include one.rc\n");
        write("repo/.hg/one.rc", "%include two.rc\n");
        write("repo/.hg/two.rc", "%include one.rc\n");
        assertThatThrownBy(() -> load(Map.of("HGRCPATH", ""))).isInstanceOf(RepoFormatException.class);
    }

    @Test
    void C15_같은_파일을_고리가_아닌_두_곳에서_포함하는_것은_거절하지_않는다() throws IOException {
        write("repo/.hg/hgrc", "%include shared.rc\n[x]\nk=1\n%include shared.rc\n");
        write("repo/.hg/shared.rc", "[s]\nv=1\n");
        assertThat(load(Map.of("HGRCPATH", "")).get("s", "v")).isEqualTo("1");
    }

    @Test
    void C2_HGRCPATH_는_없을_때와_빈_값일_때가_다르다_항목의_변수와_틸데를_펼친다() throws IOException {
        write("home/.hgrc", "[u]\nk=home\n");
        write("home/.config/hg/hgrc", "[u]\nk=xdg\nonly=xdg\n");
        Map<String, String> noRcPath = new LinkedHashMap<>(Map.of("HOME", d.resolve("home").toString()));
        ConfigSet unset = load(noRcPath);
        assertThat(unset.get("u", "k")).as("C-3: ~/.config/hg/hgrc 가 ~/.hgrc 를 이긴다").isEqualTo("xdg");
        assertThat(unset.get("u", "only")).isEqualTo("xdg");

        Map<String, String> empty = new LinkedHashMap<>(noRcPath);
        empty.put("HGRCPATH", "");
        assertThat(load(empty).get("u", "k")).as("빈 값이면 사용자 파일을 읽지 않는다").isNull();

        write("one.rc", "[p]\nk=1\n");
        write("two.rc", "[p]\nk=2\n");
        Map<String, String> expand = Map.of("HOME", d.toString(), "X", d.toString(), "HGRCPATH", "~/one.rc:${X}/two.rc:$NOPE/x.rc");
        assertThat(load(expand).get("p", "k")).isEqualTo("2");
    }

    @Test
    void C2_폴더_항목은_rc_파일만_바이트_순으로_읽고_하위_폴더는_읽지_않는다() throws IOException {
        write("rcd/a.rc", "[o]\nk=a\n");
        write("rcd/Z.rc", "[o]\nk=Z\nz=Z\n");
        write("rcd/c.txt", "[o]\nk=txt\n");
        write("rcd/sub/s.rc", "[o]\nk=sub\n");
        ConfigSet c = load(Map.of("HGRCPATH", d.resolve("rcd").toString()));
        assertThat(c.get("o", "k")).as("Z.rc 가 a.rc 앞").isEqualTo("a");
        assertThat(c.get("o", "z")).isEqualTo("Z");
    }

    @Test
    void C5_HGRCSKIPREPO_는_빈_값이어도_저장소_파일을_읽지_않는다() throws IOException {
        write("repo/.hg/hgrc", "[r]\nk=1\n");
        assertThat(load(Map.of("HGRCPATH", "")).get("r", "k")).isEqualTo("1");
        assertThat(load(Map.of("HGRCPATH", "", "HGRCSKIPREPO", "")).get("r", "k")).isNull();
    }

    @Test
    void C7_저장소를_새로_얻을_때마다_파일의_현재_내용이_반영된다() throws IOException {
        write("repo/.hg/hgrc", "[r]\nk=1\n");
        assertThat(load(Map.of("HGRCPATH", "")).get("r", "k")).isEqualTo("1");
        write("repo/.hg/hgrc", "[r]\nk=2\n");
        assertThat(load(Map.of("HGRCPATH", "")).get("r", "k")).isEqualTo("2");
    }

    @Test
    void C6_저장소_설정_파일이_있는데_읽을_수_없으면_설정_오류다() throws IOException {
        Path p = write("repo/.hg/hgrc", "[r]\nk=1\n");
        Files.setPosixFilePermissions(p, java.util.Set.of());
        try {
            assertThatThrownBy(() -> load(Map.of("HGRCPATH", ""))).isInstanceOf(RepoFormatException.class)
                    .hasMessageContaining("cannot read the repository config file");
        } finally {
            Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    @Test
    void C20_서버가_읽는_키의_값이_형에_맞지_않으면_조용히_기본값을_쓰지_않는다() throws IOException {
        write("repo/.hg/hgrc", "[server]\nuncompressed = maybe\nmaxhttpheaderlen = big\nconcurrent-push-mode = lax\n"
                + "[phases]\nnew-commit = hidden\n");
        ServerSettings s = new ServerSettings(load(Map.of("HGRCPATH", "")));
        assertThatThrownBy(s::uncompressed).isInstanceOf(RepoFormatException.class)
                .hasMessage("server.uncompressed is not a boolean ('maybe')");
        assertThatThrownBy(s::maxHttpHeaderLen).hasMessage("server.maxhttpheaderlen is not a valid integer ('big')");
        // an unknown value is treated as strict rather than as an error (V06 observation: hg only drops the checkheads=related advertisement)
        assertThat(s.concurrentPushMode()).isEqualTo(ServerSettings.ConcurrentPushMode.STRICT);
        assertThatThrownBy(s::phasesNewCommit).isInstanceOf(RepoFormatException.class);
    }

    @Test
    void 서버_설정의_기본값은_5절_표와_같다() throws IOException {
        ServerSettings s = new ServerSettings(load(Map.of("HGRCPATH", "")));
        assertThat(s.uncompressed()).isTrue();
        assertThat(s.uncompressedAllowSecret()).isFalse();
        assertThat(s.preferUncompressed()).isFalse();
        assertThat(s.bundle2Stream()).isTrue();
        assertThat(s.maxHttpHeaderLen()).isEqualTo(1024);
        assertThat(s.compressionEngines()).isEmpty();
        assertThat(s.zlibLevel()).isEqualTo(-1);
        assertThat(s.zstdLevel()).isEqualTo(3);
        assertThat(s.concurrentPushMode()).isEqualTo(ServerSettings.ConcurrentPushMode.CHECK_RELATED);
        assertThat(s.bundle1()).isTrue();
        assertThat(s.bundle1Push()).isTrue();
        assertThat(s.bookmarksPushkeyCompat()).isTrue();
        assertThat(s.phasesPublish()).isTrue();
        assertThat(s.phasesNewCommit()).isEqualTo("draft");
        assertThat(s.pushvarsServer()).isFalse();
        assertThat(s.uiTimeout()).isEqualTo(600);
        assertThat(s.uiTimeoutWarn()).isZero();
        assertThat(s.uiRollback()).isTrue();
        assertThat(s.uiUsername()).isNull();
        assertThat(s.uiLargeFileLimit()).isEqualTo(-1);
        assertThat(s.uiArchiveMeta()).isTrue();
        assertThat(s.censorPolicy()).isEqualTo("abort");
        assertThat(s.lfsDisableUserCache()).as("서버 기본은 true(hg 는 false; S09 D-14)").isTrue();
        assertThat(s.lfsServe()).isTrue();
        assertThat(s.largefilesMinSizeMiB()).isEqualTo(10.0);
    }

    @Test
    void censor_policy_는_ignore_만_ignore_이고_다른_값은_오류가_아니라_abort_이다_hg_7_2_관찰() throws IOException {
        for (String v : new String[] {"bogus", "warn", "IGNORE", "Ignore", "abort"}) {
            write("repo/.hg/hgrc", "[censor]\npolicy = " + v + "\n");
            assertThat(new ServerSettings(load(Map.of("HGRCPATH", ""))).censorPolicy()).as(v).isEqualTo("abort");
        }
        write("repo/.hg/hgrc", "[censor]\npolicy = ignore\n");
        assertThat(new ServerSettings(load(Map.of("HGRCPATH", ""))).censorPolicy()).isEqualTo("ignore");
    }

    @Test
    void bundle1_하위_키는_없으면_server_bundle1_의_값을_따른다() throws IOException {
        write("repo/.hg/hgrc", "[server]\nbundle1 = false\nbundle1.pull = true\nbundle1gd.push = true\n");
        ServerSettings s = new ServerSettings(load(Map.of("HGRCPATH", "")));
        assertThat(s.bundle1()).isFalse();
        assertThat(s.bundle1Push()).isFalse();
        assertThat(s.bundle1Pull()).isTrue();
    }

    @Test
    void C24_모르는_확장은_경고만_하고_계속한다_켜짐과_꺼짐과_별칭() throws IOException {
        write("repo/.hg/hgrc", "[extensions]\nlfs =\nhgext.largefiles =\nlargefiles = !\nsomething =\nclonebundles = !\nfrom_path = /x/y.py\n");
        Extensions.State st = Extensions.resolve(load(Map.of("HGRCPATH", "")));
        assertThat(st.enabled()).containsExactlyInAnyOrder("lfs", "largefiles");
        assertThat(st.warnings()).hasSize(2).allSatisfy(w -> assertThat(w).startsWith("*** failed to import extension"));
    }

    @Test
    void C24b_required_가_참인_켜진_확장을_불러오지_못하면_저장소를_여는_작업이_실패한다() throws IOException {
        write("repo/.hg/hgrc", "[extensions]\nnosuch =\nnosuch:required = yes\n");
        assertThatThrownBy(() -> Extensions.resolve(load(Map.of("HGRCPATH", ""))))
                .isInstanceOf(RepoFormatException.class).hasMessageContaining("failed to import extension \"nosuch\"");
        write("repo/.hg/hgrc", "[extensions]\nnosuch =\nother = !\n*:required = true\nother:required = yes\n");
        assertThatThrownBy(() -> Extensions.resolve(load(Map.of("HGRCPATH", "")))).isInstanceOf(RepoFormatException.class);
        write("repo/.hg/hgrc", "[extensions]\nnosuch =\n*:required = true\nnosuch:required = false\n");
        assertThat(Extensions.resolve(load(Map.of("HGRCPATH", ""))).enabled()).isEmpty();
        write("repo/.hg/hgrc", "[extensions]\nnosuch = !\nnosuch:required = yes\nghost:required = yes\n");
        assertThat(Extensions.resolve(load(Map.of("HGRCPATH", ""))).warnings()).as("꺼진 것과 항목 없는 :required").isEmpty();
    }

    @Test
    void C24c_파일_경로_값은_불러오지_못한_것으로_본다_required_면_실패() throws IOException {
        write("repo/.hg/hgrc", "[extensions]\nlargefiles = /nonexistent.py\n");
        Extensions.State st = Extensions.resolve(load(Map.of("HGRCPATH", "")));
        assertThat(st.enabled()).isEmpty();
        assertThat(st.warnings()).hasSize(1);
        write("repo/.hg/hgrc", "[extensions]\nlargefiles = /nonexistent.py\nlargefiles:required = true\n");
        assertThatThrownBy(() -> Extensions.resolve(load(Map.of("HGRCPATH", "")))).isInstanceOf(RepoFormatException.class);
    }

    /** S09 G-13: an invalid value of {@code largefiles.minsize} gives the same message on every path (identical to hg). */
    @Test
    void 틀린_largefiles_minsize_는_명세의_글로_거절한다() throws IOException {
        write("repo/.hg/hgrc", "[largefiles]\nminsize = abc\n");
        ServerSettings s = new ServerSettings(load(Map.of("HGRCPATH", "")));
        assertThatThrownBy(s::largefilesMinSizeMiB).isInstanceOf(RepoFormatException.class).hasMessage("largefiles: size must be number (not abc)")
                .satisfies(e -> assertThat(((RepoFormatException) e).kind()).isEqualTo(HgErrorKind.CONFIG));
    }
}
