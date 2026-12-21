package check

import io.github.search5.hg4j.BranchName
import io.github.search5.hg4j.HgCursor
import io.github.search5.hg4j.HgProgressMonitor
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.RevisionSelector
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.api.MergingCommand
import io.github.search5.hg4j.api.ParentedWriteCommand
import io.github.search5.hg4j.api.ParentsMergeCommand
import io.github.search5.hg4j.errors.HgCancelledException
import io.github.search5.hg4j.errors.HgErrorKind
import io.github.search5.hg4j.model.Changeset
import io.github.search5.hg4j.model.MergeOutcome
import io.github.search5.hg4j.spi.ContentFilter
import io.github.search5.hg4j.spi.CredentialsProvider
import io.github.search5.hg4j.spi.HgEventListener
import io.github.search5.hg4j.spi.Signer
import io.github.search5.hg4j.HgEnvironment
import java.util.concurrent.atomic.AtomicBoolean

/** Flow 15: self-typed generics, SAM conversion, sealed branching, record access, cancellation token, event listeners. */
object Flow06Idioms {
    // helpers that layer shared settings on top of self-typed generics
    fun <C : MergingCommand<C, *>> C.safely(): C = setDryRun(true).setUnionHgsigs(false)
    fun <C : ParentsMergeCommand<C>> C.withMsg(m: String): C = setMessage(m).setAllowAncestorMerge(true)
    fun <C : ParentedWriteCommand<C>> C.noHooks(): C = setHooks(null)

    fun chained(hg: Hg, l: NodeId, r: NodeId): MergeOutcome =
        hg.merge().safely().withMsg("m").setP1(l).setP2(r).call()

    // record components are reachable both as accessor methods (c.node()) and as properties (c.node)
    fun record(c: Changeset): String = "${c.node} ${c.node()} ${c.user().text()} ${c.description}"

    // sealed branching (exhaustive, no else)
    fun describe(s: RevisionSelector): String = when (s) {
        is RevisionSelector.Any -> s.text()
        is RevisionSelector.Rev -> s.value().toString()
        is RevisionSelector.Node -> s.node().toHex()
        is RevisionSelector.HexPrefix -> s.hex()
        is RevisionSelector.Name -> s.name()
        is RevisionSelector.Tip -> "tip"
        is RevisionSelector.NullRevision -> "null"
        is RevisionSelector.WorkingParent -> "."
    }

    // cancellation token: implementing a single method is enough for SAM conversion
    val cancelled = AtomicBoolean(false)
    fun pullCancellable(hg: Hg, url: String): String = try {
        hg.pull().setSource(url).setProgressMonitor(HgProgressMonitor { cancelled.get() }).call(); "ok"
    } catch (e: HgCancelledException) {
        if (e.kind() == HgErrorKind.TIMEOUT) "timeout" else "cancelled"
    }

    // SAM conversion (spi)
    val signer = Signer { text -> text.reversedArray() }
    val filter = ContentFilter { path, i, o -> o.write(i.readAllBytes()); println(path) }
    val listener = HgEventListener { e -> println(e) }
    val creds = CredentialsProvider { addr -> null }
    fun env(): HgEnvironment = HgEnvironment.builder().eventListener { println(it) }.build()

    // cursors: the member toBoundedList(int) enforces a limit; the Kotlin extension toList() is unbounded (its different name means it must be called deliberately to read without a cap); sequences also work
    fun cursor(c: HgCursor<Changeset>): Int = c.use { cur ->
        val a: List<Changeset> = cur.toBoundedList(10) // member: bounded
        val b = cur.map { it.node() }                 // Iterable extension
        a.size + b.size
    }
    fun unbounded(c: HgCursor<Changeset>): List<Changeset> = c.use { it.toList() }   // Kotlin extension: no upper bound

    // checks that constant names do not clash with Kotlin reserved words
    val bn = BranchName("default")
    val kinds = HgErrorKind.entries.size
}
