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
package io.github.search5.hg4j.internal.ssh;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.nio.file.Path;

/**
 * 측정용 실행 파일(시험이 아님; V15). 표준 입력의 SSH 세션 하나를 저장소 하나에 대해 처리하고 표준 출력에 응답을 쓴다. 실제 hg 의
 * {@code hg -R 경로 serve --stdio} 와 같은 입출력 모양이라 같은 입력 생성기와 같은 /usr/bin/time 으로 견줄 수 있다.
 * 사용: {@code 저장소 경로}.
 */
public final class S09SshServeBench {
    private S09SshServeBench() {}

    public static void main(String[] a) throws Exception {
        serve(a[0], System.in, System.out);
        System.out.flush();
    }

    /** 세션 하나를 처리한다(서블릿 API 가 없는 클래스 로더에서 부르는 시험이 쓴다). */
    public static void serve(String repo, java.io.InputStream in, java.io.OutputStream out) throws Exception {
        try (Hg hg = Hg.open(Path.of(repo), OpenOptions.defaults())) {
            HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(in, out, System.err, false);
        }
    }
}
