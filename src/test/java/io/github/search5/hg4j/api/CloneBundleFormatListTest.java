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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.CloneBundleRefreshResult;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 자동 생성 형식 목록 설정 값의 모양(읽기 보강 R3b2-48). 실제 hg 7.2 의 {@code admin::clone-bundles-refresh}(2026-12-04 관찰): 빈 항목과
 * 앞뒤 공백은 건너뛰고, 쉼표 아닌 공백도 구분자이며, 같은 이름이 둘이어도 되고, 모르는 이름과 대문자({@code GZIP-V2})와 {@code ;} 이음은
 * 형식 오류로 중단한다. 이 라이브러리는 같은 이름 중복을 한 번만 만든다(같은 파일이므로 달라지는 것은 없음).
 */
class CloneBundleFormatListTest {
    private Path work;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        work = SafeFiles.newTempDir("cbfl-");
        repo = work.resolve("r");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        Files.writeString(repo.resolve("f"), "1\n");
        S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c1", "-u", "t", "-d", "0 0"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private CloneBundleRefreshResult refresh(String formats) throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=" + formats + "\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n");
        var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> { }, b -> { })).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            return h.cloneBundles().call();
        }
    }

    @Test
    void 빈_항목과_공백과_중복은_받아들인다() throws Exception {
        assertThat(refresh("gzip-v2,,none-v2").created()).hasSize(2);
        for (String f : new String[] {" gzip-v2 , none-v2 ", "gzip-v2 none-v2"}) {
            Files.deleteIfExists(repo.resolve(".hg/clonebundles.manifest"));
            assertThat(refresh(f).created().size() + refresh(f).skipped().size()).as(f).isGreaterThanOrEqualTo(1);
        }
        assertThat(refresh("gzip-v2,gzip-v2").created().size()).isLessThanOrEqualTo(1);
    }

    @Test
    void 대문자와_모르는_이름과_세미콜론_이음은_거절한다() {
        for (String f : new String[] {"GZIP-V2", "bogus", "gzip-v2,bogus", "gzip-v2;none-v2"}) {
            assertThatThrownBy(() -> refresh(f)).as(f).isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
        }
    }

    /** S05 G-1a: 쉼표나 공백으로 나누고 빈 항목은 버리며 같은 이름은 하나다. 남는 것이 없으면 꺼짐(성공, 아무것도 만들지 않음). */
    @Test
    void S05_G_1a_공백_구분과_중복과_쉼표뿐() throws Exception {
        for (String off : new String[] {",", ",,,", "", "   "}) {
            CloneBundleRefreshResult r = refresh(off);
            assertThat(r.created()).as("[" + off + "]").isEmpty();
            assertThat(repo.resolve(".hg/clonebundles.manifest")).as("[" + off + "]").doesNotExist();
        }
        assertThat(refresh(",gzip-v2  none-v2,gzip-v2,").created()).hasSize(2);
    }

    @Test
    void S05_G_1a_틀린_항목이_하나라도_있으면_아무것도_만들지_않는다() {
        for (String f : new String[] {"gzip-v2,bogus", "bogus gzip-v2", "\"\"", "gzip-v2 \"\"", "x;y"}) {
            assertThatThrownBy(() -> refresh(f)).as(f).isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
            assertThat(repo.resolve(".hg/clonebundles.manifest")).as(f).doesNotExist();
            assertThat(repo.resolve(".hg/bundle-cache")).as(f).doesNotExist();
        }
    }
}
