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
package apiusage;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHookAbortException;
import io.github.search5.hg4j.hooks.HgPostHook;
import io.github.search5.hg4j.hooks.PushkeyContext;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.server.LfsServing;
import io.github.search5.hg4j.server.WireCommands;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** Flows 12-14: hook registration and HTTP and SSH server handling. Hook bodies may throw checked exceptions directly. */
public final class JFlow05Server {
    private JFlow05Server() {}

    record Update(String key, String oldValue, String newValue) {}

    static final class Session {
        final List<NodeId> nodes = new ArrayList<>();
        final List<Update> updates = new ArrayList<>();
    }

    static void record(Session s, PushkeyContext ctx) {
        s.updates.add(new Update(ctx.key(), ctx.oldValue(), ctx.newValue()));
    }

    static void log(PushkeyContext ctx) {
        System.getLogger("audit").log(System.Logger.Level.INFO, ctx.key());
    }

    /** Post hooks return nothing, so a void lambda or a method reference works as is. For a named post hook see {@code namedPost}. */
    static HgHooks auditHooks() {
        HgPostHook<PushkeyContext> audit = ctx -> log(ctx);
        return HgHooks.builder()
                .onPostPushkey(ctx -> log(ctx))
                .onPostChangegroup(ctx -> System.getLogger("audit").log(System.Logger.Level.INFO, ctx.nodes().size()))
                .namedPost("audit", ctx -> System.getLogger("audit").log(System.Logger.Level.INFO, ctx.point()))
                .build();
    }

    static HgServerPolicy policy(Session s, String user) {
        HgHooks hooks = HgHooks.builder()
                .onPrePushkey(ctx -> {
                    if (ctx.namespace().equals("bookmarks") && ctx.key().startsWith("yona/")) {
                        throw new HgHookAbortException("예약 이름표는 쓸 수 없다");
                    }
                    return true;
                })
                .onPostPushkey(ctx -> record(s, ctx))
                .onPostChangegroup(ctx -> {
                    s.nodes.addAll(ctx.nodes());
                    s.nodes.addAll(ctx.revealedNodes());
                    // A hook body may let the checked HgException propagate (HgPostHook.run also declares Exception). A post hook has no return value, so no return statement is needed
                    ctx.repository().changesets().setNodes(ctx.nodes()).call();
                })
                .onPreCommitChangeset(ctx -> ctx.user().equals(user))
                .build();
        return HgServerPolicy.builder().hooks(hooks).build();
    }

    static void http(Hg hg, HgServerPolicy p, boolean lfsOn, HttpServletRequest req, HttpServletResponse res,
            String who, String cmd) throws IOException {
        HgHttpServer server = HgHttpServer.builder(hg, p)
                .enforceWebPermissions(false)
                .basePath("/o/n")
                .lfsServing(lfsOn ? LfsServing.FOLLOW_CONFIG : LfsServing.DISABLED)
                .remoteUser(r -> who)
                .readOnlyResolver(r -> r.getMethod().equals("GET"))
                .build();
        if (!WireCommands.isKnownCommand(cmd)) {
            res.setStatus(400);
            return;
        }
        if (server.isWriteRequest(req) && who.isEmpty()) {
            res.setStatus(401);
            return;
        }
        server.service(req, res);
    }

    static void ssh(Hg hg, HgServerPolicy p, InputStream in, OutputStream out, OutputStream err, boolean writable)
            throws IOException {
        HgSshServer.builder(hg, p).remoteAddress("1.2.3.4").build().handle(in, out, err, !writable);
    }

    static void sshReject(InputStream in, OutputStream out, OutputStream err) throws IOException {
        HgSshServer.reject(in, out, err, "권한 없음");
    }
}
