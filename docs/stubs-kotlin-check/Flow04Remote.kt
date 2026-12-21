package check

import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.RevisionSelector
import io.github.search5.hg4j.api.Hg
import io.github.search5.hg4j.errors.HgAuthException
import io.github.search5.hg4j.errors.HgErrorKind
import io.github.search5.hg4j.errors.HgException
import io.github.search5.hg4j.errors.HgRepositoryException
import io.github.search5.hg4j.errors.HgTransportException
import io.github.search5.hg4j.lfs.LfsMode
import io.github.search5.hg4j.query.ArchiveFormat
import io.github.search5.hg4j.transport.BundleCompression
import io.github.search5.hg4j.transport.BundleSpec
import io.github.search5.hg4j.transport.Credentials
import io.github.search5.hg4j.repo.ServerFeatures
import java.io.OutputStream
import java.nio.file.Path

/** Flows 9-11: pull, import, bundles, fork, archive, status, LFS, error branching. */
object Flow04Remote {
    fun pull(hg: Hg, url: String, id: String?, pw: String?): List<NodeId> {
        val cmd = hg.pull().setSource(url)
        if (id != null && pw != null) cmd.setCredentials(Credentials.password(id, pw.toCharArray()))
        return try { cmd.call().newNodes() } catch (e: HgAuthException) { emptyList() }
    }

    fun import(dir: Path, url: String) {
        Hg.init().setDirectory(dir).setInitialConfiguration(ServerFeatures.builder().lfs(true).build()).call()
            .use { it.pull().setSource(url).call() }
    }

    fun prRef(fork: Hg, target: Hg, file: Path, node: NodeId, ref: String): List<NodeId> {
        val b = fork.includingSecret().bundle()
            .setSpec(BundleSpec.of(BundleCompression.NONE, 3))
            .setRevisions(listOf(RevisionSelector.Node(node)))
            .setDestination(target).setOutput(file).call()
        if (!b.written()) return emptyList()
        val r = target.includingSecret().unbundle().setSource(file).setNewAsSecret(true)
            .setBookmark(ref, node, true).call()
        val left = r.unfetchedObjects().map { it }
        if (left.isNotEmpty()) target.includingSecret().fetchObjects().setSourceRepository(fork)
            .setChangesets(r.newNodes()).call()
        return r.newNodes()
    }

    fun forkIt(src: Hg, dir: Path) {
        src.fork().setDestination(dir).setDestinationName("a/b").call()
        Hg.open(dir).use { it.configure().setServerFeatures(ServerFeatures.builder().lfs(true).build()).call() }
    }

    fun archive(hg: Hg, node: NodeId, out: OutputStream) =
        hg.archive().setRevision(node).setFormat(ArchiveFormat.ZIP).setOutput(out).setPrefix(".").setMeta(false).call()

    fun changed(hg: Hg, parent: NodeId, node: NodeId, max: Int) =
        hg.status().setFrom(parent).setTo(node).call().use { it.toBoundedList(max) }
            .map { "${it.status()} ${it.path()} ${it.copySource()}" }

    fun cross(a: Hg, b: Hg, x: NodeId, y: NodeId) = a.status().setFrom(x).setTo(y).setOtherRepository(b).call().use { it.toBoundedList(10) }

    fun sigs(hg: Hg, node: NodeId) =
        hg.sigLinesAt().setRevision(RevisionSelector.Node(node)).call().use { c ->
            c.asSequence().filter { it.state() == io.github.search5.hg4j.model.SigLine.State.OK }
                .associate { it.nodeField() to it.signingText() }
        }

    fun lfs(hg: Hg, head: NodeId) =
        hg.lfsFiles().setRevision(RevisionSelector.Node(head)).setMode(LfsMode.ALL).call().map { it.path() to it.size() }

    fun classify(block: () -> Unit): String = try { block(); "ok" }
    catch (e: HgAuthException) { "auth" }
    catch (e: HgTransportException) { "transport ${e.kind()}" }
    catch (e: HgRepositoryException) {
        if (e.kind() == HgErrorKind.LOCKED) "locked ${e.lockState()}" else "repo"
    }
    catch (e: HgException) {
        when (e.kind()) { HgErrorKind.CANCELLED -> "cancelled"; HgErrorKind.HOOK -> "hook"; else -> "other" }
    }
}
