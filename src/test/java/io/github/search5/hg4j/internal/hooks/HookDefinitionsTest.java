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
package io.github.search5.hg4j.internal.hooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S03 8.1: hook definitions and their order (H-1 to H-4), including the order recorded in the multi-priority reference scene. */
class HookDefinitionsTest {
    private static List<String> names(HookFixture f, String type, String... rc) throws Exception {
        return HookDefinitions.forType(f.config(rc), type).stream().map(HookDefinition::name).toList();
    }

    @Test
    void 정답_multi_priority_는_우선순위가_큰_것_먼저_같으면_정의_순서다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            List<String> got = names(f, "pretxnchangegroup",
                    "[hooks]\npretxnchangegroup =\npretxnchangegroup.b = echo ran-b\npretxnchangegroup.a = echo ran-a\n"
                            + "pretxnchangegroup.c = echo ran-c\npriority.pretxnchangegroup.c = 5\npretxnchangegroup.d = echo ran-d\n"
                            + "priority.pretxnchangegroup.d = -1\npretxnchangegroup.e =\n");
            assertThat(got).containsExactly("pretxnchangegroup.c", "pretxnchangegroup.b", "pretxnchangegroup.a", "pretxnchangegroup.d");
        }
    }

    @Test
    void H2_뒤_파일이_같은_이름을_다시_정의하면_뒤_자리로_옮기고_값도_바뀐다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            List<HookDefinition> defs = HookDefinitions.forType(
                    f.config("[hooks]\nincoming.a = one\nincoming.b = two\n", "[hooks]\nincoming.a = three\n"), "incoming");
            assertThat(defs).extracting(HookDefinition::name).containsExactly("incoming.b", "incoming.a");
            assertThat(defs.get(1).value()).isEqualTo("three");
        }
    }

    @Test
    void H2_접미사의_글자_순서가_아니라_정의_순서다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            assertThat(names(f, "changegroup", "[hooks]\nchangegroup.z = 1\nchangegroup.a = 2\nchangegroup = 3\n"))
                    .containsExactly("changegroup.z", "changegroup.a", "changegroup");
        }
    }

    @Test
    void H1_값이_빈_항목은_없는_것이고_뒤_파일의_빈_값이_앞_파일의_훅을_끈다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            assertThat(names(f, "incoming", "[hooks]\nincoming.a = x\nincoming.b = y\n", "[hooks]\nincoming.a =\n"))
                    .containsExactly("incoming.b");
        }
    }

    @Test
    void H1_priority_와_run_with_plain_은_훅이_아니고_종류는_이름_앞부분과_정확히_같아야_한다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            String rc = "[hooks]\npriority.incoming.a = 2\nincoming.a:run-with-plain = no\nincoming.a = x\n"
                    + "pretxnclose-bookmark.b = y\npretxnclose.c = z\nincominga = w\n";
            assertThat(names(f, "incoming", rc)).containsExactly("incoming.a");
            assertThat(names(f, "pretxnclose", rc)).containsExactly("pretxnclose.c");
            assertThat(names(f, "pretxnclose-bookmark", rc)).containsExactly("pretxnclose-bookmark.b");
            HookDefinition d = HookDefinitions.forType(f.config(rc), "incoming").get(0);
            assertThat(d.priority()).isEqualTo(2);
            assertThat(d.plain()).isEqualTo(RunWithPlain.NO);
            assertThat(d.type()).isEqualTo("incoming");
        }
    }

    @Test
    void 이름에_점이_더_있으면_처음_점_앞이_종류다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookDefinition d = HookDefinitions.forType(f.config("[hooks]\nincoming.a.b = x\n"), "incoming").get(0);
            assertThat(d.name()).isEqualTo("incoming.a.b");
        }
    }

    @Test
    void 우선순위와_run_with_plain_의_값이_틀리면_설정_오류다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            assertThatThrownBy(() -> HookDefinitions.forType(f.config("[hooks]\nincoming.a = x\npriority.incoming.a = high\n"), "incoming"))
                    .isInstanceOf(RepoFormatException.class).hasMessageContaining("priority");
            assertThatThrownBy(() -> HookDefinitions.forType(f.config("[hooks]\nincoming.a = x\nincoming.a:run-with-plain = maybe\n"), "incoming"))
                    .isInstanceOf(RepoFormatException.class);
        }
    }

    /** R3-13, observed with hg 7.2: {@code run-with-plain} must be lowercase {@code auto} or a boolean; any other value (including {@code AUTO}) is a configuration error "is not a boolean". */
    @Test
    void R3_13_run_with_plain_은_auto_또는_논리값이다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            for (String yes : List.of("yes", "true", "ON", "1", "always")) {
                assertThat(plainOf(f, yes)).as(yes).isEqualTo(RunWithPlain.YES);
            }
            for (String no : List.of("no", "false", "OFF", "0", "never")) {
                assertThat(plainOf(f, no)).as(no).isEqualTo(RunWithPlain.NO);
            }
            assertThat(plainOf(f, "auto")).isEqualTo(RunWithPlain.AUTO);
            for (String bad : List.of("AUTO", "Auto", "maybe", "2")) {
                assertThatThrownBy(() -> plainOf(f, bad)).as(bad).isInstanceOf(RepoFormatException.class)
                        .hasMessageContaining("incoming.a:run-with-plain is not a boolean ('" + bad + "')");
            }
        }
    }

    private static RunWithPlain plainOf(HookFixture f, String value) throws Exception {
        return HookDefinitions.forType(f.config("[hooks]\nincoming.a = x\nincoming.a:run-with-plain = " + value + "\n"), "incoming")
                .get(0).plain();
    }

    /**
     * R3-13, observed with hg 7.2 (using pretxncommit): {@code pretxncommit.} with an empty suffix is a hook, while {@code .pretxncommit} with a leading dot and
     * {@code PretxnCommit} with different case are not hooks (and raise no error). Hooks of one kind run in file order, and a larger {@code priority.<full name>}
     * runs earlier. A key such as {@code priority.a} that is not a full hook name, and {@code run-with-plain.<name>}, have no effect. A non-integer
     * priority is a configuration error.
     */
    @Test
    void R3_13_훅_이름의_비정상_모양은_실제_hg_와_같이_다룬다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit. = x\n.pretxncommit = y\nPretxnCommit = z\n"))
                    .containsExactly("pretxncommit.");
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit.A = x\npretxncommit.a = y\n")).containsExactly("pretxncommit.A",
                    "pretxncommit.a");
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit.b = x\npretxncommit.a = y\npretxncommit.c = z\n"))
                    .containsExactly("pretxncommit.b", "pretxncommit.a", "pretxncommit.c");
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit.a = x\npretxncommit.b = y\npriority.pretxncommit.b = 5\n"))
                    .containsExactly("pretxncommit.b", "pretxncommit.a");
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit.a = x\npretxncommit.b = y\npriority.b = 5\n"))
                    .containsExactly("pretxncommit.a", "pretxncommit.b");
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit.a = x\npretxncommit.b = y\npriority.pretxncommit.a = -3\n"
                    + "priority.pretxncommit.b = 2\n")).containsExactly("pretxncommit.b", "pretxncommit.a");
            assertThat(names(f, "pretxncommit", "[hooks]\npretxncommit.a = x\npriority.nosuch = x\n")).containsExactly("pretxncommit.a");
            assertThat(plainDefault(f)).isEqualTo(RunWithPlain.YES);
            for (String bad : List.of("x", "1.5", "")) {
                assertThatThrownBy(() -> HookDefinitions.forType(f.config("[hooks]\npretxncommit.a = x\npriority.pretxncommit.a = " + bad
                        + "\n"), "pretxncommit")).as("priority=" + bad).isInstanceOf(RepoFormatException.class)
                                .hasMessageContaining("hooks.priority.pretxncommit.a is not a valid integer ('" + bad + "')");
            }
        }
    }

    private static RunWithPlain plainDefault(HookFixture f) throws Exception {
        return HookDefinitions.forType(f.config("[hooks]\npretxncommit.a = x\nrun-with-plain.pretxncommit.a = no\n"), "pretxncommit")
                .get(0).plain();
    }

    @Test
    void H3_거절할_수_있는_종류와_사후_종류() {
        for (String t : List.of("prelock", "prewlock", "pretxnopen", "prechangegroup", "pretxnchangegroup", "prepushkey",
                "pretxnclose", "pretxnclose-bookmark", "pretxnclose-phase", "preoutgoing", "prelistkeys",
                "pretransmit-inline-clone-bundle", "precommit", "pretxncommit", "pretag")) {
            assertThat(HookKinds.supported(t)).as(t).isTrue();
            assertThat(HookKinds.rejectable(t)).as(t).isTrue();
        }
        for (String t : List.of("pushkey", "txnclose", "txnclose-bookmark", "txnclose-phase", "changegroup", "incoming",
                "outgoing", "listkeys", "txnabort", "commit", "tag")) {
            assertThat(HookKinds.supported(t)).as(t).isTrue();
            assertThat(HookKinds.rejectable(t)).as(t).isFalse();
        }
    }

    @Test
    void D11_명령_훅과_preupdate_update_는_지원하지_않는다() {
        for (String t : List.of("pre-pull", "post-commit", "fail-push", "preupdate", "update", "pre-serve", "bogus")) {
            assertThat(HookKinds.supported(t)).as(t).isFalse();
        }
    }

    @Test
    void 형이_있는_Java_시점은_다섯_종류에_있다() {
        assertThat(HookKinds.javaPoint("prepushkey")).isEqualTo(io.github.search5.hg4j.hooks.HookPoint.PRE_PUSHKEY);
        assertThat(HookKinds.javaPoint("pushkey")).isEqualTo(io.github.search5.hg4j.hooks.HookPoint.POST_PUSHKEY);
        assertThat(HookKinds.javaPoint("prechangegroup")).isEqualTo(io.github.search5.hg4j.hooks.HookPoint.PRE_CHANGEGROUP);
        assertThat(HookKinds.javaPoint("changegroup")).isEqualTo(io.github.search5.hg4j.hooks.HookPoint.POST_CHANGEGROUP);
        assertThat(HookKinds.javaPoint("pretxncommit")).isEqualTo(io.github.search5.hg4j.hooks.HookPoint.PRE_COMMIT_CHANGESET);
        assertThat(HookKinds.javaPoint("incoming")).isNull();
    }
}
