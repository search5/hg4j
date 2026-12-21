package check

import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.hooks.HgHookAbortException
import io.github.search5.hg4j.hooks.HgHooks
import io.github.search5.hg4j.server.HgHttpServer
import io.github.search5.hg4j.server.HgServerPolicy
import io.github.search5.hg4j.server.HgSshServer
import io.github.search5.hg4j.server.LfsServing
import io.github.search5.hg4j.server.WireCommands
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.BookmarkMove
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.InputStream
import java.io.OutputStream

/** Flows 12-14: registering hooks, serving HTTP and SSH. */
object Flow05Server {
    class Session { val nodes = mutableListOf<NodeId>(); val updates = mutableListOf<Triple<String, String?, String?>>() }

    /** Post hooks return nothing. A named post hook is registered with namedPost. */
    fun auditHooks(): HgHooks = HgHooks.builder()
        .onPostPushkey { ctx -> println(ctx.key()) }
        .namedPost("audit") { ctx -> println(ctx.point()) }
        .build()

    fun policy(s: Session, user: String): HgServerPolicy {
        val h = HgHooks.builder()
            .onPrePushkey { ctx ->
                if (ctx.namespace() == "bookmarks" && ctx.key().startsWith("yona/"))
                    throw HgHookAbortException("예약 이름표는 쓸 수 없다")
                true
            }
            .onPostPushkey { ctx -> s.updates += Triple(ctx.key(), ctx.oldValue(), ctx.newValue()) }
            .onPostChangegroup { ctx ->
                s.nodes += ctx.nodes()
                ctx.repository().changesets().setNodes(ctx.nodes()).call()
            }
            .onPreCommitChangeset { it.user() == user }
            .build()
        return HgServerPolicy.builder().hooks(h).build()
    }

    fun http(hg: Hg, p: HgServerPolicy, lfsOn: Boolean, req: HttpServletRequest, res: HttpServletResponse, who: String, cmd: String) {
        val server = HgHttpServer.builder(hg, p)
            .enforceWebPermissions(false)
            .basePath("/o/n")
            .lfsServing(if (lfsOn) LfsServing.FOLLOW_CONFIG else LfsServing.DISABLED)
            .remoteUser { who }
            .readOnlyResolver { r -> r.method == "GET" }
            .build()
        if (!WireCommands.isKnownCommand(cmd)) { res.status = 400; return }
        val write = server.isWriteRequest(req)
        if (write && who.isEmpty()) { res.status = 401; return }
        server.service(req, res)
    }

    fun ssh(hg: Hg, p: HgServerPolicy, i: InputStream, o: OutputStream, e: OutputStream, writable: Boolean) {
        HgSshServer.builder(hg, p).remoteAddress("1.2.3.4").build().handle(i, o, e, !writable)
    }

    fun sshReject(i: InputStream, o: OutputStream, e: OutputStream) = HgSshServer.reject(i, o, e, "권한 없음")
}
