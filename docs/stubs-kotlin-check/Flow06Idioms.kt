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

/** 흐름 15: 자기 형 제네릭, SAM, sealed 분기, 레코드 접근, 취소 토큰, 이벤트 수신. */
object Flow06Idioms {
    // 자기 형 제네릭 위에 응용 공통 설정을 얹는 도우미
    fun <C : MergingCommand<C, *>> C.safely(): C = setDryRun(true).setUnionHgsigs(false)
    fun <C : ParentsMergeCommand<C>> C.withMsg(m: String): C = setMessage(m).setAllowAncestorMerge(true)
    fun <C : ParentedWriteCommand<C>> C.noHooks(): C = setHooks(null)

    fun chained(hg: Hg, l: NodeId, r: NodeId): MergeOutcome =
        hg.merge().safely().withMsg("m").setP1(l).setP2(r).call()

    // 레코드 요소는 접근자 메서드(c.node()) 와 속성(c.node) 둘 다 된다
    fun record(c: Changeset): String = "${c.node} ${c.node()} ${c.user().text()} ${c.description}"

    // sealed 분기(else 없이 빠짐없이)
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

    // 취소 토큰: 메서드 하나만 구현하면 SAM 변환이 된다
    val cancelled = AtomicBoolean(false)
    fun pullCancellable(hg: Hg, url: String): String = try {
        hg.pull().setSource(url).setProgressMonitor(HgProgressMonitor { cancelled.get() }).call(); "ok"
    } catch (e: HgCancelledException) {
        if (e.kind() == HgErrorKind.TIMEOUT) "timeout" else "cancelled"
    }

    // SAM 변환(spi)
    val signer = Signer { text -> text.reversedArray() }
    val filter = ContentFilter { path, i, o -> o.write(i.readAllBytes()); println(path) }
    val listener = HgEventListener { e -> println(e) }
    val creds = CredentialsProvider { addr -> null }
    fun env(): HgEnvironment = HgEnvironment.builder().eventListener { println(it) }.build()

    // 커서: 한도 있는 toBoundedList(int), 무제한 확장 toList()(이름이 달라 상한 없이 읽으려면 일부러 불러야 한다), 시퀀스
    fun cursor(c: HgCursor<Changeset>): Int = c.use { cur ->
        val a: List<Changeset> = cur.toBoundedList(10) // 멤버(상한)
        val b = cur.map { it.node() }                 // Iterable 확장
        a.size + b.size
    }
    fun unbounded(c: HgCursor<Changeset>): List<Changeset> = c.use { it.toList() }   // Kotlin 확장: 상한 없음

    // 상수 이름이 Kotlin 예약어와 부딪히는가
    val bn = BranchName("default")
    val kinds = HgErrorKind.entries.size
}
