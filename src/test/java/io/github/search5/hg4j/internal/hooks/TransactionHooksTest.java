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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S03 H-11 to H-14: builds the hook environment from a transaction context. A fake context is used, so no real S02 transaction is needed. */
class TransactionHooksTest {
    private static String hooksRc() {
        StringBuilder sb = new StringBuilder("[hooks]\n");
        for (String t : new String[] {"pretxnopen", "pretxnchangegroup", "pretxnclose", "txnclose", "changegroup"}) {
            sb.append(t).append(" = echo \"$HG_HOOKNAME id=$HG_TXNID name=$HG_TXNNAME pending=${HG_PENDING-none} "
                    + "bm=${HG_BOOKMARK_MOVED-unset} ph=${HG_PHASES_MOVED-unset} src=${HG_SOURCE-unset} url=${HG_URL-unset} x=${HG_X-unset}\"\n");
        }
        return sb.toString();
    }

    private record FakeTxn(String id, String name, Path repoRoot) implements TransactionHooks.Transaction {}

    @Test
    void H12_트랜잭션_id_는_TXN_콜론_16진수_40자이고_매번_다르다() {
        String a = TransactionHooks.newId();
        assertThat(a).matches("TXN:[0-9a-f]{40}");
        assertThat(TransactionHooks.newId()).isNotEqualTo(a);
    }

    @Test
    void 환경은_트랜잭션_값과_공통_값에_종류별_PENDING_과_사건_표시를_더한_것이다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            String id = TransactionHooks.newId();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Map<String, String> common = new LinkedHashMap<>();
            common.put("HG_SOURCE", "serve");
            common.put("HG_URL", HookUrls.http("127.0.0.1", null));
            TransactionHooks h = new TransactionHooks(f.runner(hooksRc()), new FakeTxn(id, "serve", f.repo), common, out);
            h.fire("pretxnopen", Map.of(), null);
            h.fire("pretxnchangegroup", Map.of("HG_X", "1"), null);
            h.bookmarkMoved();
            h.pendingWritten(); // HG_PENDING for pretxnclose is set only after the pending files have been written (the parenthesis in the 8.3 table)
            h.fire("pretxnclose", Map.of(), null);
            h.phasesMoved();
            h.fire("txnclose", Map.of(), null);
            h.fire("changegroup", Map.of(), null);
            String real = Path.of(HookValues.pending(f.repo)).toString();
            String url = "remote:http:127.0.0.1:";
            assertThat(out.toString(StandardCharsets.UTF_8).split("\n")).containsExactly(
                    "pretxnopen id=" + id + " name=serve pending=none bm=unset ph=unset src=serve url=" + url + " x=unset",
                    "pretxnchangegroup id=" + id + " name=serve pending=" + real + " bm=unset ph=unset src=serve url=" + url + " x=1",
                    "pretxnclose id=" + id + " name=serve pending=" + real + " bm=1 ph=unset src=serve url=" + url + " x=unset",
                    "txnclose id=" + id + " name=serve pending=none bm=1 ph=1 src=serve url=" + url + " x=unset",
                    // changegroup and incoming have no BOOKMARK_MOVED or PHASES_MOVED (8.3 table, reference scene http-compat-off)
                    "changegroup id=" + id + " name=serve pending=none bm=unset ph=unset src=serve url=" + url + " x=unset");
        }
    }

    @Test
    void HG_PENDING_은_닫기_전_훅에만_있고_심볼릭_링크를_푼_실제_경로다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            Path link = f.dir.resolve("viaLink");
            Files.createSymbolicLink(link, f.repo);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HookRunner runner = new HookRunner(f.config(hooksRc()), new HookRuntime(link, f.baseEnv, null, f.environmentHooks), null);
            TransactionHooks h = new TransactionHooks(runner, new FakeTxn(TransactionHooks.newId(), "unbundle", link), Map.of(), out);
            h.fire("pretxnchangegroup", Map.of(), null);
            h.fire("txnclose", Map.of(), null);
            String[] lines = out.toString(StandardCharsets.UTF_8).split("\n");
            assertThat(lines[0]).contains("pending=" + f.repo.toRealPath());
            assertThat(lines[1]).contains("pending=none");
        }
    }

    @Test
    void 거절은_결과로_돌려주고_출력은_훅_출력_그대로다() throws Exception {
        try (HookFixture f = new HookFixture()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            TransactionHooks h = new TransactionHooks(f.runner("[hooks]\npretxnclose = echo no; exit 1\n"),
                    new FakeTxn(TransactionHooks.newId(), "serve", f.repo), Map.of(), out);
            HookResult r = h.fire("pretxnclose", Map.of(), null);
            assertThat(r.rejected()).isTrue();
            assertThat(r.message()).isEqualTo("pretxnclose hook exited with status 1");
            assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("no\n");
        }
    }
}
