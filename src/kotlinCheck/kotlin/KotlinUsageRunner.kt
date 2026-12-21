package check

import io.github.search5.hg4j.FileContent
import io.github.search5.hg4j.HgCursor
import io.github.search5.hg4j.HgProgressMonitor
import io.github.search5.hg4j.HgScope
import io.github.search5.hg4j.HgUser
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.OpenOptions
import io.github.search5.hg4j.RevisionSelector
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.api.MergeCommand
import io.github.search5.hg4j.errors.HgErrorKind
import io.github.search5.hg4j.errors.HgException
import io.github.search5.hg4j.errors.HgLookupException
import io.github.search5.hg4j.errors.HgRejectedException
import io.github.search5.hg4j.model.Changeset
import io.github.search5.hg4j.model.MergeOutcome
import io.github.search5.hg4j.write.BookmarkExpectation
import io.github.search5.hg4j.write.FileChange
import io.github.search5.hg4j.write.FileMode
import io.github.search5.hg4j.write.ParentSpec
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runner for the Kotlin usage check (V25). Calls the flow functions in docs/stubs-kotlin-check against a real repository and returns the names of the checks that passed, in order.
 * On a mismatch [check] throws. KotlinUsageTest (Java) calls this object through a separate class loader.
 */
object KotlinUsageRunner {
    private val passed = mutableListOf<String>()

    private fun check(name: String, ok: Boolean, what: () -> String = { name }) {
        if (!ok) throw AssertionError("확인 실패: $name: ${what()}")
    }

    private inline fun step(name: String, body: () -> Unit) {
        body()
        passed += name
    }

    private fun put(path: String, text: String) =
        FileChange.Put(path, FileContent.of(text.toByteArray()), FileMode.REGULAR)

    private fun commit(hg: Hg, parent: ParentSpec, user: String, msg: String, vararg changes: FileChange): NodeId {
        val c = hg.commit().setParent(parent).setUser(HgUser(user)).setMessage(msg)
        for (ch in changes) c.addChange(ch)
        return c.call().node()
    }

    @JvmStatic
    fun run(dir: Path): List<String> {
        passed.clear()
        val repo = dir.resolve("repo")
        Files.createDirectories(repo)

        // Flow 1: init, open and close (use), scope, inspect
        lateinit var root: NodeId
        step("init-open-tip-inspect") {
            Flow01Open.init(repo)
            check("valid", Flow01Open.isValid(repo))
            check("empty tip is null", Flow01Open.tip(repo) == null)
            Flow01Open.withSecret(repo)
            Flow01Open.open(repo, "o", "n").use { hg ->
                check("scope", hg.scope() == HgScope.VISIBLE || !hg.scope().includesSecret())
                val scopeName = when (hg.scope()) { // sealed: all three values, no else
                    is HgScope.Visible -> "visible"
                    is HgScope.IncludingSecret -> "secret"
                    is HgScope.IncludingSecretAndHidden -> "hidden"
                }
                check("scope when", scopeName == "visible" && hg.includingSecretAndHidden().use { it.scope().includesHidden() })
                root = commit(hg, ParentSpec.Root(), "a", "첫 커밋", put("a.txt", "one\n"), put("README.md", "hi\n"))
            }
            check("tip is root", Flow01Open.tip(repo) == root)
            Flow01Open.configure(repo)
        }

        lateinit var main1: NodeId
        lateinit var side1: NodeId
        step("commit-and-read") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                main1 = commit(hg, ParentSpec.Node(root), "a", "main", put("a.txt", "one\nmain\n"))
                side1 = commit(hg, ParentSpec.Node(root), "b", "side", put("b.txt", "side\n"))
                check("parentOf", Flow02Read.parentOf(hg, main1) == root)
                check("parentOf root", Flow02Read.parentOf(hg, root) == null)
                Flow02Read.changeset(hg, main1)
                check("many", Flow02Read.many(hg, listOf(main1, side1)).size == 2)
                check("page", Flow02Read.page(hg, main1, "a.txt", 0, 10).map { it.node() } == listOf(main1, root))
                check("lastChange", Flow02Read.lastChange(hg, main1, "a.txt")?.node() == main1)
                check("range", Flow02Read.range(hg, main1, listOf(root), 10).map { it.node() } == listOf(main1))
                check("ancestor", Flow02Read.ancestor(hg, root, main1) && !Flow02Read.ancestor(hg, side1, main1))
                Flow02Read.folder(hg, main1, "")
                // annotate: line 0 belongs to root's author a, line 1 (main) is also a; out-of-range lines and missing files are ignored
                check("annotate authors", Flow02Read.authorsOfLines(hg, main1, "a.txt", setOf(0, 1, 99)) == setOf("a"))
                check("annotate unknown file", Flow02Read.authorsOfLines(hg, main1, "nope.txt", setOf(0)).isEmpty())
                val ann = hg.annotate().setRevision(main1).setPath("a.txt").call()
                check("annotate shape", ann.lineCount() == 2 && ann.origin(0).node() == root && ann.origin(1).node() == main1 &&
                    ann.originLine(1) == 2 && ann.lines().size == 2 && !ann.isBinary)
                check("pathKind", Flow02Read.pathKind(hg, main1, "a.txt").startsWith("file") &&
                    Flow02Read.pathKind(hg, main1, "nope") == "none")
                check("readme", Flow02Read.readme(hg, main1, setOf("README.md", "README"))?.decodeToString() == "hi\n")
                Flow02Read.file(hg, main1, "a.txt")
                Flow02Read.lfsMissing(hg, main1, "a.txt")
                check("defaultTip", Flow02Read.defaultTip(hg) != null)
                Flow04Remote.changed(hg, root, main1, 10).also { check("status", it.size == 1, { "$it" }) }
            }
        }

        step("tags-and-resolve") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                hg.bookmark().setName("rel").setTarget(main1).call()
                Flow03Write.makeTag(hg, "v1", root, main1, "a", "tag v1", "rel")
                check("tag listed", Flow02Read.tags(hg)["v1"] == root.toHex())
                check("resolve tag", Flow02Read.resolve(hg, "refs/tags/v1") == root)
                check("resolve hex", Flow02Read.byHexPrefix(hg, root.toHex().substring(0, 12)) == root)
                check("resolve unknown", Flow02Read.resolve(hg, "nosuchname") == null)
                check("bookmark", Flow02Read.resolve(hg, "refs/heads/rel") != null)
                check("bookmarks", Flow02Read.bookmarks(hg).any { it.first == "rel" })
                var exists = ""
                try { hg.tag().setNames(listOf("v1")).setTarget(root).setParent(ParentSpec.Node(main1)).setUser(HgUser("a")).call() } catch (e: HgRejectedException) { exists = e.kind().name }
                check("tag exists kind", exists == "TAGEXISTS", { exists })
                Flow03Write.bookmarkMove(hg, "tmp", root)
            }
        }

        // OnceOnly proxy: a command object is usable only once, and setters return the same object
        step("once-only-proxy") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                val cmd = hg.changesets()
                val same = cmd.addNode(root)
                check("setter returns same proxy", same === cmd)
                check("command object is a JDK Proxy seen through its interface", java.lang.reflect.Proxy.isProxyClass(cmd.javaClass))
                check("toString works", cmd.toString().isNotEmpty())
                check("hashCode equals", cmd == cmd && cmd.hashCode() == cmd.hashCode())
                cmd.call()
                var second = ""
                try { cmd.call() } catch (e: IllegalStateException) { second = "call" }
                check("second call refused", second == "call")
                try { cmd.addNode(main1) } catch (e: IllegalStateException) { second += "+set" }
                check("setter after call refused", second == "call+set")
                // a missing required argument does not count as use
                val r = hg.resolve()
                try { r.call() } catch (e: IllegalArgumentException) { second = "arg" }
                check("missing arg is IllegalArgument", second == "arg")
                check("retry after fix", r.setName("v1").call() == root)
                // that a closed handle refuses further use is already covered by the Java tests; here we only check that use{} calls close
                val h2 = Flow01Open.open(repo, "o", "n")
                h2.use { }
                var closed = false
                try { h2.tip().call() } catch (e: HgException) { closed = true } catch (e: IllegalStateException) { closed = true }
                check("closed handle refuses", closed)
            }
        }

        step("self-typed-generics") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                val o = Flow06Idioms.chained(hg, main1, side1)
                check("chained dry-run is Created", o is MergeOutcome.Created, { "$o" })
                val m: MergeCommand = hg.merge()
                val a = with(Flow06Idioms) { m.safely() }
                check("safely returns the same command type", a === m)
            }
        }

        step("sealed-record-enum") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                val c: Changeset = hg.changesets().addNode(main1).call()[main1]!!
                check("record property syntax", Flow06Idioms.record(c).contains(main1.toHex()))
                check("describe", Flow06Idioms.describe(RevisionSelector.Tip()) == "tip" &&
                    Flow06Idioms.describe(RevisionSelector.Rev(3)) == "3" &&
                    Flow06Idioms.describe(RevisionSelector.Node(main1)) == main1.toHex())
                check("enum entries", HgErrorKind.entries.isNotEmpty() && HgErrorKind.valueOf("UNKNOWN") == HgErrorKind.UNKNOWN)
                check("destructure-like access", c.parent1() == root && !c.parent2().let { it.isZero.not() })
            }
        }

        step("sam-conversions") {
            check("signer", Flow06Idioms.signer.sign("abc".toByteArray()).decodeToString() == "cba")
            val out = java.io.ByteArrayOutputStream()
            Flow06Idioms.filter.apply("p", "xyz".byteInputStream(), out)
            check("filter", out.toString() == "xyz")
            Flow06Idioms.env()
            val mon = HgProgressMonitor { true }
            check("monitor", mon.isCancelled)
            Flow01Open.open(repo, "o", "n").use { hg ->
                // closed local port: if the cancellation token is seen first the result is cancelled, otherwise a transport error (Kotlin catches both as HgException subclasses)
                val r = try { Flow06Idioms.pullCancellable(hg, "http://127.0.0.1:1/x") } catch (e: HgException) { "transport:" + e.kind() }
                check("cancellable pull maps cancel", r == "cancelled" || r.startsWith("transport:"), { r })
            }
        }

        step("nullability") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                // @Nullable returns are handled with ?. and the others used directly: warnings are errors (-Werror), so a wrong annotation fails to compile
                val v: String? = hg.config().get("no", "such")
                check("absent config", v?.length == null)
                val c = hg.changesets().addNode(root).call()[root]
                check("map get is nullable", c?.user()?.text() == "a")
            }
        }

        step("cursor-and-sequence") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                val n = Flow06Idioms.cursor(hg.log().setStart(main1).call())
                check("cursor is single-pass (second read is empty)", n == 2, { "$n" })
                check("unbounded", Flow06Idioms.unbounded(hg.log().setStart(main1).call()).size == 2)
                val seq = hg.log().setStart(main1).call().use { it.asSequence().map { c -> c.node() }.toList() }
                check("sequence", seq == listOf(main1, root))
                val cur: HgCursor<Changeset> = hg.log().setStart(main1).call()
                cur.use { check("iterator", it.iterator().hasNext()) }
            }
        }

        step("error-classes") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                check("lookup", Flow04Remote.classify { hg.resolve().setName("zzz-none").call() } == "other")
                val rc = Flow04Remote.classify { hg.tag().setNames(listOf("a:b")).setTarget(root).setParent(ParentSpec.Node(side1)).setUser(HgUser("a")).call() }
                check("rejected is classified", rc == "other" || rc == "repo", { rc })
                check("auth path ok", Flow04Remote.classify { } == "ok")
                var kind: HgErrorKind? = null
                try { hg.resolve().setName("zzz-none").call() } catch (e: HgLookupException) { kind = e.kind() }
                check("kind", kind == HgErrorKind.UNKNOWN)
                try { hg.tag().setNames(listOf("a:b")).setTarget(root).setParent(ParentSpec.Node(side1)).setUser(HgUser("a")).call() } catch (e: HgRejectedException) { kind = e.kind() }
                check("rejected kind", kind == HgErrorKind.TAGNAME, { "$kind" })
            }
        }

        step("merge-and-graft") {
            Flow01Open.open(repo, "o", "n").use { hg ->
                check("canMerge", Flow03Write.canMerge(hg, main1, side1))
                check("dry-run", Flow03Write.mergeDryRun(hg, main1, side1))
                hg.bookmark().setName("land").setTarget(main1).call()
                val merged = Flow03Write.merge(hg, main1, side1, "m", "병합", "land")
                check("merged", merged != null)
                val x = Flow03Write.rebase(hg, merged!!, listOf(side1), true)
                check("rebase dry-run yields no new node or null", x == null || x != merged)
                // the flow example's commit deletes c.txt, which does not exist, so rejection is correct (the error kind is visible from Kotlin)
                var rej = ""
                try { Flow03Write.commit(hg, merged) } catch (e: HgRejectedException) { rej = e.kind().name }
                check("delete of a missing file is rejected", rej.isNotEmpty(), { rej })
                val c2 = hg.commit().setParent(ParentSpec.Node(merged)).setUser(HgUser("a")).setMessage("m")
                    .setBookmark("main", BookmarkExpectation.Absent())
                    .addChange(FileChange.Put("x.sh", FileContent { java.io.ByteArrayInputStream(ByteArray(1)) }, FileMode.EXECUTABLE))
                    .addChange(FileChange.Delete("b.txt"))
                    .call()
                check("commit with bookmark", c2.bookmarkMoves().size == 1 && c2.node() != merged)
            }
        }

        step("server-sam") {
            // Passes the server-side functional interfaces compiled from Java as Kotlin lambdas (compilation was already covered by Flow 5; here they are actually invoked)
            val h = Flow05Server.auditHooks()
            check("hooks built", h.toString().isNotEmpty())
            val p = Flow05Server.policy(Flow05Server.Session(), "a")
            check("policy built", p.toString().isNotEmpty())
        }
        return passed.toList()
    }
}
