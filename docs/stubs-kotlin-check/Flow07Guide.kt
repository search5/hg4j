package check

import io.github.search5.hg4j.HgEnvironment
import io.github.search5.hg4j.HgUser
import io.github.search5.hg4j.NodeId
import io.github.search5.hg4j.OpenOptions
import io.github.search5.hg4j.api.Hg
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime

/**
 * 흐름 7: 이관 안내에 실린 Kotlin 예와 새 API 호출. 컴파일만 확인한다(실행하지 않는다).
 * 안내의 예는 이 파일에서 컴파일된 모양을 그대로 옮긴 것이다.
 */
object Flow07Guide {
    /** 풀 리퀘스트 병합: base 는 기본 핸들, secret 이 든 명령만 includingSecret() 로 만든다. */
    fun pullRequestMerge(dir: Path, env: HgEnvironment, owner: String, name: String, targetHex: String, prHeadHex: String,
                         loginId: String, email: String, message: String) {
        Hg.open(dir, OpenOptions.defaults().environment(env).displayName("$owner/$name")).use { hg ->
            val outcome = hg.includingSecret().merge()
                .setP1(NodeId.fromHex(targetHex))
                .setP2(NodeId.fromHex(prHeadHex))
                .setUser(HgUser("$loginId <$email>"))
                .setMessage(message)
                .setDate(OffsetDateTime.now())
                .call()
            check(outcome.toString().isNotEmpty())

            // 병합 가능 여부(저장소에 쓰지 않음)
            val tr = hg.includingSecret().treeMerge()
                .setOurs(NodeId.fromHex(targetHex)).setTheirs(NodeId.fromHex(prHeadHex)).call()
            check(tr.toString().isNotEmpty())

            // 병합 미리 보기
            val a = NodeId.fromHex(targetHex)
            val b = NodeId.fromHex(prHeadHex)
            val preview = hg.includingSecret().merge().setP1(a).setP2(b)
                .setAllowAncestorMerge(true).setDryRun(true).call()
            check(preview.toString().isNotEmpty())

            // rebase 가능 여부 미리 보기
            val g = hg.includingSecret().graft()
                .setDestination(NodeId.fromHex(targetHex)).setSources(listOf(NodeId.fromHex(prHeadHex)))
                .setUser(HgUser("$loginId <$email>")).setDate(OffsetDateTime.now())
                .setDryRun(true).call()
            check(g.toString().isNotEmpty())
        }
    }

    /** 3.1b 절: branch 캐시 예열과 조회 마감. */
    fun warmAndDeadline(hg: Hg) {
        val warmed = hg.warmBranchCache().call()
        check(warmed.toString().isNotEmpty())
        hg.log().setTimeout(Duration.ofSeconds(30)).call()
        hg.branches().setTimeout(Duration.ofSeconds(30)).call()
        hg.status().setTimeout(Duration.ofSeconds(30)).call()
    }
}
