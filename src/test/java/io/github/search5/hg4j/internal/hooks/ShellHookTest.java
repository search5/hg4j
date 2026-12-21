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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.search5.hg4j.internal.hooks.HookFixture.Ran;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S03 8.2 to 8.6 shell hook execution (H-3 to H-9, H-13, H-17, J-14). Runs with the real {@code /bin/sh} inside a temporary folder only. */
class ShellHookTest {
    @Test
    void H5_이어지는_줄은_여러_명령이_되고_작업_폴더는_저장소_루트다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\nprechangegroup = echo one\n  pwd\n", "prechangegroup");
            assertThat(r.result().rejected()).isFalse();
            assertThat(r.output()).isEqualTo("one\n" + f.repo.toRealPath() + "\n");
        }
    }

    @Test
    void H13_저장소를_심볼릭_링크로_열어도_작업_폴더는_실제_경로이고_HG_PENDING_도우미도_실제_경로다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Path link = f.dir.resolve("link");
            Files.createSymbolicLink(link, f.repo);
            HookRunner r = new HookRunner(f.config("[hooks]\npretxnchangegroup = pwd -P; echo $HG_PENDING\n"),
                    new HookRuntime(link, f.baseEnv, null, f.environmentHooks), null);
            Map<String, String> env = Map.of("HG_PENDING", HookValues.pending(link));
            Ran ran = f.run(r, "pretxnchangegroup", env);
            String real = f.repo.toRealPath().toString();
            assertThat(ran.output()).isEqualTo(real + "\n" + real + "\n");
            assertThat(HookValues.pending(link)).isEqualTo(real);
        }
    }

    @Test
    void H6_환경은_서버_프로세스_환경에_HG_변수를_더한_것이고_이름과_종류가_붙는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            f.baseEnv.put("SERVER_ONLY", "yes");
            HookRunner r = f.runner("[hooks]\nincoming.x = echo \"$HG_HOOKNAME|$HG_HOOKTYPE|$HG_NODE|[$HG_OLD]|$SERVER_ONLY\"\n");
            Ran ran = f.run(r, "incoming", Map.of("HG_NODE", "abc", "HG_OLD", ""));
            assertThat(ran.output()).isEqualTo("incoming.x|incoming|abc|[]|yes\n");
        }
    }

    @Test
    void D7_HG_변수는_지정한_경로_없으면_PATH_의_hg_그것도_없으면_변수_없음() throws Exception {
        try (HookFixture f = new HookFixture()) {
            String rc = "[hooks]\nincoming = echo \"HG=${HG-unset}\"\n";
            Path bin = f.dir.resolve("bin");
            Files.createDirectories(bin);
            f.baseEnv.put("PATH", bin.toString());
            assertThat(f.run(rc, "incoming").output()).isEqualTo("HG=unset\n");
            Path hg = Files.createFile(bin.resolve("hg"));
            hg.toFile().setExecutable(true);
            f.baseEnv.put("PATH", bin + ":" + f.dir);
            assertThat(f.run(rc, "incoming").output()).isEqualTo("HG=" + hg + "\n");
            Path custom = f.dir.resolve("custom-hg");
            f.hgExecutable = custom;
            assertThat(f.run(rc, "incoming").output()).isEqualTo("HG=" + custom + "\n");
        }
    }

    /** S03 H-33: an {@code hg} found through an empty or relative {@code PATH} entry could be an executable inside the repository, so it is not a candidate for {@code HG}. */
    @Test
    void H33_PATH_의_빈_항목과_상대_항목은_건너뛴다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            String rc = "[hooks]\nincoming = echo \"HG=${HG-unset}\"\n";
            Path bin = f.dir.resolve("bin");
            Files.createDirectories(bin);
            Path inRepo = Files.createFile(f.repo.resolve("hg"));
            inRepo.toFile().setExecutable(true);
            for (String path : new String[] {":" + bin, bin + ":", bin + "::" + bin, ".:" + bin}) {
                f.baseEnv.put("PATH", path);
                assertThat(f.run(rc, "incoming").output()).as(path).isEqualTo("HG=unset\n");
            }
            Path real = Files.createFile(bin.resolve("hg"));
            real.toFile().setExecutable(true);
            f.baseEnv.put("PATH", ":.:" + bin);
            assertThat(f.run(rc, "incoming").output()).isEqualTo("HG=" + real + "\n");
        }
    }

    @Test
    void H7_HGPLAIN_기본과_yes_는_1_no_와_auto_는_서버에_없을_때_빈_값() throws Exception {
        try (HookFixture f = new HookFixture()) {
            String rc = "[hooks]\nprechangegroup.dflt = echo dflt=${HGPLAIN-unset}\nprechangegroup.yes = echo yes=${HGPLAIN-unset}\n"
                    + "prechangegroup.no = echo no=${HGPLAIN-unset}\nprechangegroup.auto = echo auto=${HGPLAIN-unset}\n"
                    + "prechangegroup.yes:run-with-plain = yes\nprechangegroup.no:run-with-plain = no\n"
                    + "prechangegroup.auto:run-with-plain = auto\n";
            assertThat(f.run(rc, "prechangegroup").output()).isEqualTo("dflt=1\nyes=1\nno=\nauto=\n");
        }
    }

    @Test
    void H7b_상속된_HGPLAIN_이_있으면_no_는_그래도_빈_값이고_auto_는_1_이다_hg_7_2_관찰() throws Exception {
        String rc = "[hooks]\nprechangegroup.yes = echo yes=${HGPLAIN-unset}\nprechangegroup.no = echo no=${HGPLAIN-unset}\n"
                + "prechangegroup.auto = echo auto=${HGPLAIN-unset}\nprechangegroup.yes:run-with-plain = yes\n"
                + "prechangegroup.no:run-with-plain = no\nprechangegroup.auto:run-with-plain = auto\n";
        for (String[] inherited : new String[][] {{"HGPLAIN", "7"}, {"HGPLAIN", ""}, {"HGPLAINEXCEPT", "i18n"}, {"HGPLAINEXCEPT", ""}}) {
            try (HookFixture f = new HookFixture()) {
                f.baseEnv.put(inherited[0], inherited[1]);
                assertThat(f.run(rc, "prechangegroup").output()).as(inherited[0] + "=" + inherited[1])
                        .isEqualTo("yes=1\nno=\nauto=1\n");
            }
        }
        try (HookFixture f = new HookFixture()) {
            assertThat(f.run(rc, "prechangegroup").output()).as("상속 없음").isEqualTo("yes=1\nno=\nauto=\n");
        }
    }

    @Test
    void H9_종료_상태가_0_이_아니면_거절_종류는_멈추고_이름은_접미사까지_쓴다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\nprechangegroup.a = echo ran-a; exit 2\nprechangegroup.b = echo ran-b\n", "prechangegroup");
            assertThat(r.result().rejected()).isTrue();
            assertThat(r.result().message()).isEqualTo("prechangegroup.a hook exited with status 2");
            assertThat(r.output()).isEqualTo("ran-a\n");
            assertThat(r.result().ran()).containsExactly("prechangegroup.a");
        }
    }

    @Test
    void H3_사후_종류는_실패해도_나머지를_모두_돌리고_경고_줄을_출력에_이어_쓴다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\nchangegroup.a = echo ran-a; exit 2\nchangegroup.b = echo ran-b\n", "changegroup");
            assertThat(r.result().rejected()).isFalse();
            assertThat(r.output()).isEqualTo("ran-a\nwarning: changegroup.a hook exited with status 2\nran-b\n");
            assertThat(r.result().warnings()).containsExactly("warning: changegroup.a hook exited with status 2");
        }
    }

    @Test
    void H9_없는_프로그램은_셸의_안내와_127_이다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\nprechangegroup = s03-no-such-program\n", "prechangegroup");
            assertThat(r.result().message()).isEqualTo("prechangegroup hook exited with status 127");
            assertThat(r.output()).contains("s03-no-such-program").contains("not found");
        }
    }

    @Test
    void H9_셸이_자식의_신호를_전하면_128_더하기_n_이다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\nprechangegroup = sh -c 'kill -TERM $$'\n", "prechangegroup");
            assertThat(r.result().message()).isEqualTo("prechangegroup hook exited with status 143");
        }
    }

    /** S03 H-8. */
    @Test
    void H8_표준_입력은_바로_끝이어서_읽는_훅이_멈추지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookRunner r = f.runner("[hooks]\nprechangegroup = read line; echo \"status=$? line=[$line]\"\n");
            Ran ran = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> f.run(r, "prechangegroup", Map.of()));
            assertThat(ran.output()).isEqualTo("status=1 line=[]\n");
        }
    }

    @Test
    void H17_표준_출력과_표준_오류는_쓴_순서대로_합쳐지고_마지막_줄바꿈_없는_출력도_그대로다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\nprechangegroup = echo out1; echo err1 >&2; echo out2; printf tail\n", "prechangegroup");
            assertThat(r.output()).isEqualTo("out1\nerr1\nout2\ntail");
        }
    }

    @Test
    void H6a_환경_값이_운영체제_한도를_넘으면_그_훅의_실패다_거절_종류는_깨끗이_거절하고_경로를_싣지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            String big = "x".repeat(200_000);
            HookRunner pre = f.runner("[hooks]\nprechangegroup.a = echo ran\nprechangegroup.b = echo never\n");
            Ran r = f.run(pre, "prechangegroup", Map.of("HG_USERVAR_BIG", big));
            assertThat(r.result().rejected()).isTrue();
            assertThat(r.result().message()).startsWith("prechangegroup.a hook").doesNotContain(f.dir.toString());
            assertThat(r.output()).isEmpty();

            HookRunner post = f.runner("[hooks]\nchangegroup.a = echo ran-a\nchangegroup.b = echo ran-b\n");
            Ran p = f.run(post, "changegroup", Map.of("HG_USERVAR_BIG", big));
            assertThat(p.result().rejected()).isFalse();
            assertThat(p.result().warnings()).hasSize(2).allSatisfy(w -> assertThat(w).doesNotContain(f.dir.toString()));
            assertThat(p.result().ran()).containsExactly("changegroup.a", "changegroup.b");
        }
    }

    @Test
    void H6a_값에_NUL_이_있어도_그_훅의_실패다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run(f.runner("[hooks]\nprepushkey = echo hi\n"), "prepushkey", Map.of("HG_NEW", "a\0b"));
            assertThat(r.result().rejected()).isTrue();
            assertThat(r.output()).isEmpty();
        }
    }

    @Test
    void J14_출력_보낼_곳이_끊겨도_훅은_끝까지_돌고_다음_사후_훅도_돈다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookRunner r = f.runner("[hooks]\nchangegroup.a = echo first; echo second\nchangegroup.b = echo third > " + f.dir.resolve("b.txt") + "\n");
            OutputStream broken = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("끊김");
                }
            };
            HookResult res = r.run("changegroup", Map.of(), null, broken);
            assertThat(res.rejected()).isFalse();
            assertThat(res.ran()).containsExactly("changegroup.a", "changegroup.b");
            assertThat(Files.readString(f.dir.resolve("b.txt"))).isEqualTo("third\n");
        }
    }

    @Test
    void H17a_큰_출력도_모으지_않고_흘려_보낸다_64MiB() throws Exception {
        try (HookFixture f = new HookFixture()) {
            HookRunner r = f.runner("[hooks]\nincoming = head -c 67108864 /dev/zero\n");
            long[] count = new long[1];
            OutputStream counting = new OutputStream() {
                @Override
                public void write(int b) {
                    count[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    count[0] += len;
                }
            };
            r.run("incoming", Map.of(), null, counting);
            assertThat(count[0]).isEqualTo(67_108_864L);
        }
    }

    @Test
    void 지원하지_않는_종류와_훅이_없는_종류는_아무것도_돌리지_않는다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Ran r = f.run("[hooks]\npre-pull = echo no\nupdate = echo no\n", "pre-pull");
            assertThat(r.result().ran()).isEmpty();
            assertThat(r.result().rejected()).isFalse();
            assertThat(f.run("[hooks]\nincoming = echo x\n", "changegroup").output()).isEmpty();
        }
    }
}
