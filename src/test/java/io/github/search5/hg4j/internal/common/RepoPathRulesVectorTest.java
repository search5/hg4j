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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;

/** S16 section 3: the 90 reference paths and 10 trees, plus tests derived from the P-1 spec text. */
class RepoPathRulesVectorTest {
    /** Reference scenes that hg accepts but P-1 rejects (empty component, {@code .} component, {@code .hg} variants followed by dots and spaces). */
    private static final Set<String> STRICTER_THAN_HG = Set.of("./x", "a//x", ".hg../x",
            // P-1c: .hg containing a soft hyphen (UTF-8 bytes viewed one char at a time), and .hg or .. after a backslash
            ".h\u00c2\u00adg/x", "a\\..\\b", "..\\x", ".hg\\x", "a\\.hg\\y",
            // P-1d: absolute path with a drive letter
            "c:/x");

    private static String show(byte[] b) {
        return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    @Test
    void 정답_paths_90건_중_hg_가_보인_장면은_P1_로_판정이_같다() throws Exception {
        int total = 0;
        List<String> wrong = new ArrayList<>();
        for (Object o : S16Expected.list("paths")) {
            Map<String, Object> c = Json.map(o);
            if (!c.containsKey("files_ok")) {
                continue; // scenes where hg gives no verdict because of the patch format (covered by a separate test below)
            }
            total++;
            byte[] path = Hex.decode(Json.str(c.get("path")));
            boolean hgOk = (Boolean) c.get("files_ok");
            boolean expected = STRICTER_THAN_HG.contains(show(path)) ? false : hgOk;
            if (RepoPathRules.isValidPath(path) != expected) {
                wrong.add(show(path) + " 기대 " + expected);
            }
        }
        assertThat(total).isEqualTo(83);
        assertThat(wrong).as("틀린 경로 %d/%d", wrong.size(), total).isEmpty();
    }

    @Test
    void 정답에_hg_판정이_없는_장면은_명세_P1_문장으로_판정한다() {
        // trailing dots and spaces are stripped as a run; if that yields .hg the path is rejected (P-1), but a tab is not stripped
        assertThat(RepoPathRules.isValidPath(".hg /x".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isFalse();
        assertThat(RepoPathRules.isValidPath(".hg. . /x".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isFalse();
        assertThat(RepoPathRules.isValidPath(".hg..".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isFalse();
        assertThat(RepoPathRules.isValidPath(".hg ".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isFalse();
        assertThat(RepoPathRules.isValidPath(" .hg/x".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isTrue();
        assertThat(RepoPathRules.isValidPath(".hg\t/x".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isTrue();
        assertThat(RepoPathRules.isValidPath("x ".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isTrue();
        assertThat(RepoPathRules.isValidPath("sp ace/f".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isTrue();
        assertThat(RepoPathRules.isValidPath("tab\tx".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))).isTrue();
    }

    @Test
    void 빈_값_NUL_줄바꿈_캐리지리턴은_거절한다() {
        assertThat(RepoPathRules.isValidPath(new byte[0])).isFalse();
        assertThat(RepoPathRules.isValidPath(new byte[] {'a', 0, 'b'})).isFalse();
        assertThat(RepoPathRules.isValidPath(new byte[] {'a', '\n', 'b'})).isFalse();
        assertThat(RepoPathRules.isValidPath(new byte[] {'a', '\r'})).isFalse();
    }

    @Test
    void 정답에_없는_무시_문자_U202A_U202E_U206A_U206F_도_점hg_조각으로_본다() {
        String[] ignorable = {"‪", "‫", "‬", "‭", "‮", "⁪", "⁫", "⁬", "⁭",
            "⁮", "⁯"};
        for (String z : ignorable) {
            for (String p : new String[] {".h" + z + "g/x", z + ".hg/x", ".hg" + z, ".hg" + z + "./x"}) {
                assertThat(RepoPathRules.isValidPath(p.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                    .as("거절해야 함: %s", p.replace(z, "<" + Integer.toHexString(z.charAt(0)) + ">")).isFalse();
            }
        }
    }

    private static boolean valid(String path) {
        return RepoPathRules.isValidPath(path.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void P1c_기본_무시_문자_전부를_빼고_점hg_를_판정한다() {
        int[][] ranges = {{0xAD, 0xAD}, {0x34F, 0x34F}, {0x61C, 0x61C}, {0x115F, 0x1160}, {0x17B4, 0x17B5}, {0x180B, 0x180F},
            {0x200B, 0x200F}, {0x202A, 0x202E}, {0x2060, 0x206F}, {0x3164, 0x3164}, {0xFE00, 0xFE0F}, {0xFEFF, 0xFEFF},
            {0xFFA0, 0xFFA0}, {0xFFF0, 0xFFF8}, {0x1BCA0, 0x1BCA3}, {0x1D173, 0x1D17A}, {0xE0000, 0xE0FFF}};
        for (int[] r : ranges) {
            for (int cp = r[0]; cp <= r[1]; cp++) {
                String z = new String(Character.toChars(cp));
                assertThat(valid("d/.h" + z + "g/hgrc")).as("U+%04X", cp).isFalse();
                assertThat(valid(z + "HG~1" + z)).as("U+%04X", cp).isFalse();
                assertThat(valid("a" + z + "b/x" + z + ".hg")).as("정상 이름 U+%04X", cp).isTrue();
            }
        }
    }

    @Test
    void P1c_NTFS_대체_스트림과_백슬래시_뒤의_점hg_는_거절한다() {
        for (String bad : new String[] {".hg::$INDEX_ALLOCATION/hgrc", ".HG:x", "d/.hg . ::$DATA", "hg~1:$I30", ".h\u00adg:s",
            "a\\.hg\\hgrc", ".hg\\hgrc", ".hg\\", "x/y\\HG~1", "a\\.hg.. \\b", "..\\x", "a\\..\\..\\x", "x\\.hg::$DATA"}) {
            assertThat(valid(bad)).as(bad).isFalse();
        }
    }

    @Test
    void P1c_정상_이름은_거절하지_않는다() {
        for (String ok : new String[] {"a:b", "a:.hg", ".hgx:y", ".hgtags", ".hg-x", "x.hg:1", ":", "a\\b", "a\\.hgignore",
            "a\\.\\b", "a\\...\\b", "12:30.txt", "\u2764\ufe0f.png", "\ud83d\udc68\u200d\ud83d\udc69", "\uace0\u3164.txt", "h\u00adg"}) {
            assertThat(valid(ok)).as(ok).isTrue();
        }
    }

    private static byte[] utf8(String path) {
        return path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void P1d_어느_운영_체제에서나_거절하는_이름() {
        for (String bad : new String[] {"c:/x", "C:\\x", "Z:", "c:/", "\\", "\\x", "\\\\host\\share\\x", ".. /x", "a/.. .",
            "a\\.. \\b", "d/.. . /x", "a/... /x", ".hglf/c:/x", ".hglf/\\x", ".HGLF/Z:"}) {
            for (boolean windows : new boolean[] {false, true}) {
                assertThat(RepoPathRules.isValidPath(utf8(bad), windows)).as(bad + " windows=" + windows).isFalse();
            }
            assertThat(RepoPathRules.isValidArchivePath(utf8(bad))).as(bad).isFalse();
        }
        for (String ok : new String[] {"d/c:x", "ab:c", "1:2", ":x", "é:x", "...", "..a /x", "a\\b\\", "x\\c:", ".hglf/d/c:x",
            ".hglfx/c:"}) {
            for (boolean windows : new boolean[] {false, true}) {
                assertThat(RepoPathRules.isValidPath(utf8(ok), windows)).as(ok + " windows=" + windows).isTrue();
            }
            assertThat(RepoPathRules.isValidArchivePath(utf8(ok))).as(ok).isTrue();
        }
    }

    @Test
    void P1d_드라이브_상대_이름은_Windows_서버와_archive_만_거절한다() {
        for (String name : new String[] {"c:x", "a:b", "C:x/y", "a:b\\c", "d:.hg", ".hglf/c:x"}) {
            assertThat(RepoPathRules.isValidPath(utf8(name), false)).as(name).isTrue();
            assertThat(RepoPathRules.isValidPath(utf8(name), true)).as(name).isFalse();
            assertThat(RepoPathRules.isValidArchivePath(utf8(name))).as(name).isFalse();
        }
    }

    @Test
    void hg_물결_숫자_꼴은_숫자가_있을_때만_거절한다() {
        for (String ok : new String[] {"hg~/x", "hg~a/x", "hg~1.txt", "hg8b6c~/x", "hg8b6c~x"}) {
            assertThat(RepoPathRules.isValidPath(ok.getBytes(java.nio.charset.StandardCharsets.UTF_8))).as(ok).isTrue();
        }
        for (String bad : new String[] {"hg~1", "HG~1/x", "x/Hg~12/y", "hg8b6c~1", "HG8B6C~22/x"}) {
            assertThat(RepoPathRules.isValidPath(bad.getBytes(java.nio.charset.StandardCharsets.UTF_8))).as(bad).isFalse();
        }
    }

    @Test
    void 정답_trees_10건은_P1_P3_로_판정이_같다() throws Exception {
        int total = 0;
        List<String> wrong = new ArrayList<>();
        for (Object o : S16Expected.list("trees")) {
            Map<String, Object> c = Json.map(o);
            List<RepoPathRules.Entry> entries = new ArrayList<>();
            List<Object> files = Json.list(c.get("files"));
            // the reference carries no flags, so an entry whose name is l stands for a symlink and gets flag l
            for (Object f : files) {
                byte[] p = Hex.decode(Json.str(f));
                entries.add(new RepoPathRules.Entry(p, "l".equals(show(p)) ? "l" : ""));
            }
            boolean expected = Json.num(Json.map(Json.map(c.get("hg_archive")).get("files")).get("rc")) == 0;
            total++;
            if (RepoPathRules.isValidTree(entries) != expected) {
                wrong.add(Json.str(c.get("id")) + " 기대 " + expected);
            }
        }
        assertThat(total).isEqualTo(10);
        assertThat(wrong).as("틀린 트리 %d/%d", wrong.size(), total).isEmpty();
    }

    @Test
    void 대소문자만_다른_두_파일은_허용하고_파일_아래_파일은_거절한다() {
        assertThat(RepoPathRules.isValidTree(List.of(e("A"), e("a")))).isTrue();
        assertThat(RepoPathRules.isValidTree(List.of(e("a"), e("a/b")))).isFalse();
        assertThat(RepoPathRules.isValidTree(List.of(e("a/b"), e("a")))).isFalse();
        assertThat(RepoPathRules.isValidTree(List.of(e("a/b/c"), e("a/b")))).isFalse();
        assertThat(RepoPathRules.isValidTree(List.of(e("a/b"), e("a/c"), e("ab")))).isTrue();
        assertThat(RepoPathRules.isValidTree(List.of(e("a/../x")))).isFalse();
    }

    private static RepoPathRules.Entry e(String p) {
        return new RepoPathRules.Entry(p.getBytes(java.nio.charset.StandardCharsets.UTF_8), "");
    }
}
