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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.MergingCommand;
import io.github.search5.hg4j.api.ParentedWriteCommand;
import io.github.search5.hg4j.api.ParentsMergeCommand;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgCursorException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.ContentFilter;
import io.github.search5.hg4j.spi.CredentialsProvider;
import io.github.search5.hg4j.spi.HgEventListener;
import io.github.search5.hg4j.spi.Signer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** 흐름 15: 자기 형 제네릭, 람다(SAM), sealed 분기, 레코드 접근, 취소와 마감, 이벤트 수신, 커서. */
public final class JFlow06Idioms {
    private JFlow06Idioms() {}

    // 자기 형 제네릭 위에 응용 공통 설정을 얹는 도우미: 한정 와일드카드 없이 쓸 수 있다
    static <C extends MergingCommand<C, ?>> C safely(C cmd) {
        return cmd.setDryRun(true).setUnionHgsigs(false);
    }

    static <C extends ParentsMergeCommand<C>> C withMsg(C cmd, String m) {
        return cmd.setMessage(m).setAllowAncestorMerge(true);
    }

    static <C extends ParentedWriteCommand<C>> C noHooks(C cmd) {
        return cmd.setHooks(null);
    }

    static MergeOutcome chained(Hg hg, NodeId l, NodeId r) throws HgException {
        // setter 의 반환이 구체 명령 형이라 체인 중간에서 형 변환이 필요 없다
        return hg.merge().setDryRun(true).setMessage("m").setP1(l).setP2(r).setHooks(null).call();
    }

    static MergeOutcome viaHelpers(Hg hg, NodeId l, NodeId r) throws HgException {
        return withMsg(safely(hg.merge()), "m").setP1(l).setP2(r).call();
    }

    // 레코드 요소: 접근자 메서드만
    static String record(Changeset c) {
        return c.node() + " " + c.user().text() + " " + c.description();
    }

    // sealed 분기: default 없이 빠짐없이(패턴 매칭)
    static String describe(RevisionSelector s) {
        return switch (s) {
            case RevisionSelector.Any a -> a.text();
            case RevisionSelector.Rev r -> Long.toString(r.value());
            case RevisionSelector.Node n -> n.node().toHex();
            case RevisionSelector.HexPrefix h -> h.hex();
            case RevisionSelector.Name n -> n.name();
            case RevisionSelector.Tip t -> "tip";
            case RevisionSelector.NullRevision n -> "null";
            case RevisionSelector.WorkingParent w -> ".";
        };
    }

    // 취소: 메서드 하나(isCancelled)만 구현하면 람다가 된다
    static final AtomicBoolean CANCELLED = new AtomicBoolean(false);

    static String pullCancellable(Hg hg, String url) throws HgException {
        try {
            hg.pull().setSource(url).setProgressMonitor(CANCELLED::get).call();
            return "ok";
        } catch (HgCancelledException e) {
            return e.kind() == HgErrorKind.TIMEOUT ? "timeout" : "cancelled";
        }
    }

    // 마감: 작업 전체의 시간
    static void pullWithDeadline(Hg hg, String url) throws HgException {
        hg.pull().setSource(url).setTimeout(java.time.Duration.ofSeconds(30)).call();
    }

    // 람다와 메서드 참조(spi)
    static final Signer SIGNER = text -> text.clone();
    static final ContentFilter FILTER = (path, in, out) -> {
        out.write(in.readAllBytes());
        System.out.println(path);
    };
    static final HgEventListener LISTENER = e -> System.out.println(e);
    static final CredentialsProvider CREDS = addr -> null;

    static HgEnvironment env() {
        return HgEnvironment.builder().eventListener(System.out::println).build();
    }

    // clone bundle 게시: 메서드가 둘이라 람다 하나로는 못 쓴다. 정적 팩토리로 람다 둘을 묶는다
    static final CloneBundlePublisher PUBLISHER = CloneBundlePublisher.of(
            b -> System.out.println("publish " + b), b -> System.out.println("withdraw " + b));

    // 커서: 한도 있는 toBoundedList(int), Iterable, try-with-resources
    static int cursor(HgCursor<Changeset> c) {
        try (c) {
            List<Changeset> a = c.toBoundedList(10);
            List<NodeId> b = new ArrayList<>();
            for (Changeset x : c) b.add(x.node());
            return a.size() + b.size();
        } catch (HgCursorException e) {
            return -1;
        }
    }

    // 훅 이름으로 등록(설정의 java:이름 과 연결)
    static HgHooks named() {
        return HgHooks.builder().named("audit", ctx -> true).build();
    }

    static final BranchName DEFAULT = new BranchName("default");
}
