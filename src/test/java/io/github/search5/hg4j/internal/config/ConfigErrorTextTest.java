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

import org.junit.jupiter.api.Test;

/** S03 C-12: 내부 층의 전체 경로를 공개 층의 파일 이름으로 줄이는 규칙. */
class ConfigErrorTextTest {
    @Test
    void theFilePathBecomesItsLastComponent() {
        assertThat(ConfigErrorText.forApplication("config error at /srv/r/.hg/hgrc:3: [a[b]")).isEqualTo("config error at hgrc:3: [a[b]");
        assertThat(ConfigErrorText.forApplication("config error at /srv/r/.hg/hgrc:7: unexpected leading whitespace:  x"))
                .isEqualTo("config error at hgrc:7: unexpected leading whitespace:  x");
    }

    @Test
    void errorsWithoutALineNumberAndPathsInTheBodyAreReduced() {
        assertThat(ConfigErrorText.forApplication("config error at /srv/r/.hg/hgrc: cyclic %include of /srv/r/.hg/hgrc"))
                .isEqualTo("config error at hgrc: cyclic %include of hgrc");
        assertThat(ConfigErrorText.forApplication("config error at /srv/r/.hg/hgrc:2: cannot include /srv/other/d (Is a directory)"))
                .isEqualTo("config error at hgrc:2: cannot include d (Is a directory)");
    }

    @Test
    void otherTextsStayAsTheyAre() {
        assertThat(ConfigErrorText.forApplication("lfs.retry is not a valid integer")).isEqualTo("lfs.retry is not a valid integer");
    }

    /** 조회 길({@code query()})이 만드는 것과 같은 생성자는 CONFIG 이면 전체 경로를 싣지 않는다(S03 C-12). */
    @Test
    void theRepositoryExceptionReducesThePathOfAConfigError() {
        var e = new io.github.search5.hg4j.errors.HgRepositoryException("config error at /srv/r/.hg/hgrc:3: [a[b]",
                io.github.search5.hg4j.errors.HgErrorKind.CONFIG);
        assertThat(e.getMessage()).isEqualTo("config error at hgrc:3: [a[b]");
    }
}
