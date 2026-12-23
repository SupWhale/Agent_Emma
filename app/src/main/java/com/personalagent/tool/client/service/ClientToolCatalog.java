package com.personalagent.tool.client.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.tool.client.dto.ClientToolSpec;
import com.personalagent.tool.file.FileEditTool;

/** CLI 로컬 도구 카탈로그. 이름은 서버 파일 도구와 같게 두어 모델·프롬프트가 같은 이름을 쓰게 한다. */
@Component
public class ClientToolCatalog {

    private static final String LOCATION = " (CLI를 실행한 사용자 PC의 프로젝트 디렉터리 기준)";

    /** process 호출의 결과를 기다리는 시간: poll의 wait_sec 최대 120초 + 여유 (docs/design/background-schedule-design.md 2.2). */
    static final java.time.Duration PROCESS_TIMEOUT = java.time.Duration.ofSeconds(130);

    private final Map<String, ClientToolSpec> specs;

    public ClientToolCatalog(AgentProperties props) {
        AgentProperties.ClientTools t = props.clientTools();
        Map<String, ClientToolSpec> map = new LinkedHashMap<>();
        put(map, new ClientToolSpec("file_list",
                "디렉터리 항목(파일·디렉터리)을 1단계만 나열합니다." + LOCATION,
                """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"프로젝트 루트 기준 상대 경로. 기본값 \\".\\""}
                }}""", false, t.fileTimeout()));
        put(map, new ClientToolSpec("file_read",
                "파일을 UTF-8 텍스트로 읽습니다. offset_line, limit_lines로 줄 범위를 지정할 수 있습니다. "
                        + "결과 한도를 넘으면 앞부분만 보이고, 끝에 전체 줄 수와 이어 읽을 offset_line을 알려 줍니다." + LOCATION,
                """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"프로젝트 루트 기준 상대 경로"},
                  "offset_line":{"type":"integer","description":"읽기 시작 줄 (1부터)"},
                  "limit_lines":{"type":"integer","description":"읽을 줄 수"}
                },"required":["path"]}""", false, t.fileTimeout()));
        put(map, new ClientToolSpec("file_write",
                "파일에 내용을 씁니다. 파일이 있으면 덮어쓰고(이 세션에서 file_read로 전체를 읽은 뒤에만), 상위 디렉터리가 없으면 "
                        + "만듭니다. 새 파일에만 사용하세요. "
                        + "append가 true면 기존 파일 끝에 이어 씁니다(긴 파일을 여러 번에 나눠 쓸 때)." + LOCATION,
                """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"프로젝트 루트 기준 상대 경로"},
                  "content":{"type":"string","description":"파일 전체 내용 (append면 이어 쓸 내용)"},
                  "append":{"type":"boolean","description":"true면 기존 파일 끝에 이어 씀 (기본 false)"}
                },"required":["path","content"]}""", true, t.fileTimeout()));
        put(map, new ClientToolSpec("file_edit", FileEditTool.DESCRIPTION + LOCATION,
                """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"프로젝트 루트 기준 상대 경로"},
                  %s
                },"required":["path","new_str"]}""".formatted(FileEditTool.EDIT_PROPERTIES), true, t.fileTimeout()));
        put(map, new ClientToolSpec("file_search",
                "정규식으로 파일 내용을 검색합니다. .git, node_modules, build 등은 제외합니다." + LOCATION,
                """
                {"type":"object","properties":{
                  "pattern":{"type":"string","description":"검색할 정규식"},
                  "path":{"type":"string","description":"검색 시작 디렉터리 (프로젝트 루트 기준). 기본값 \\".\\""},
                  "glob":{"type":"string","description":"파일 이름 필터 (예: *.java)"},
                  "max_results":{"type":"integer","description":"최대 결과 수 (기본 100, 최대 500)"}
                },"required":["pattern"]}""", false, t.searchTimeout()));
        long shellDefault = t.shellTimeout().toSeconds();
        long shellMax = t.shellMaxTimeout().toSeconds();
        put(map, new ClientToolSpec("shell_exec",
                "셸 명령을 프로젝트 루트에서 실행합니다. 빌드·테스트·상태 확인에 사용합니다. "
                        + "기본 " + shellDefault + "초가 지나면 중단되므로, 오래 걸리는 빌드는 timeout_sec를 늘립니다(최대 "
                        + shellMax + "초). 출력이 길어 잘리면 전체를 .pa/out/에 저장하고 결과의 output_file로 알려 줍니다"
                        + "(file_read로 필요한 줄만 읽음). yield_sec를 주면 그 시간이 지나도 끝나지 않은 명령은 백그라운드에서 "
                        + "계속 돌고 process_id를 돌려줍니다(process 도구로 기다리기·로그·중단)." + LOCATION,
                """
                {"type":"object","properties":{
                  "command":{"type":"string","description":"실행할 명령"},
                  "timeout_sec":{"type":"integer","description":"명령 제한 시간(초, 백그라운드로 넘겨도 적용). 기본 %d, 최대 %d"},
                  "yield_sec":{"type":"integer","description":"이 초(1~120)가 지나도 끝나지 않으면 기다리지 않고 process_id를 돌려줌. 생략하면 끝날 때까지 기다림"}
                },"required":["command"]}""".formatted(shellDefault, shellMax), true, t.shellTimeout()));
        put(map, new ClientToolSpec("process",
                "shell_exec의 yield_sec로 백그라운드에 둔 명령을 다룹니다. list: 목록, poll: 끝날 때까지 최대 wait_sec 기다려 "
                        + "결과(끝났으면 shell_exec와 같은 결과), log: 지금까지 출력의 끝 줄, kill: 중단." + LOCATION,
                """
                {"type":"object","properties":{
                  "action":{"type":"string","enum":["list","poll","log","kill"]},
                  "process_id":{"type":"string","description":"shell_exec가 돌려준 process_id (list 외 필수)"},
                  "wait_sec":{"type":"integer","description":"poll: 기다릴 최대 초 (0~120, 기본 30)"},
                  "tail_lines":{"type":"integer","description":"log: 끝 줄 수 (1~200, 기본 50)"}
                },"required":["action"]}""", false, PROCESS_TIMEOUT));
        this.specs = Map.copyOf(map);
    }

    private static void put(Map<String, ClientToolSpec> map, ClientToolSpec spec) {
        map.put(spec.name(), spec);
    }

    /** 카탈로그의 모든 로컬 도구 이름. */
    public java.util.Set<String> names() {
        return specs.keySet();
    }

    /** 이름으로 조회. */
    public Optional<ClientToolSpec> find(String name) {
        return Optional.ofNullable(specs.get(name));
    }

    /** 클라이언트가 선언한 이름 중 카탈로그에 있는 것만 선언 순서대로 채택한다. */
    public List<String> accept(Collection<String> declared) {
        return declared.stream().filter(specs::containsKey).distinct().toList();
    }
}
