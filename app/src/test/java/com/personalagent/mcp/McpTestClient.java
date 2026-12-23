package com.personalagent.mcp;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 테스트용 MCP 클라이언트. Stateless 서버라 세션 없이 JSON-RPC 요청을 POST로 하나씩 보낸다.
 * MCP 클라이언트처럼 Accept에 application/json과 text/event-stream을 모두 넣는다.
 */
public final class McpTestClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();
    private final URI uri;
    private final String token;
    private final AtomicInteger ids = new AtomicInteger();

    public McpTestClient(int port, String token) {
        this.uri = URI.create("http://localhost:" + port + "/mcp");
        this.token = token;
    }

    /** 인자 맵. null 값은 넣지 않는다. */
    public static Map<String, Object> args(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            if (keyValues[i + 1] != null) {
                m.put((String) keyValues[i], keyValues[i + 1]);
            }
        }
        return m;
    }

    /** HTTP 응답 그대로 (인증 확인용). headers는 이름, 값 순서. */
    public HttpResponse<String> post(URI target, String body, String... headers) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(target)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    public URI uri() {
        return uri;
    }

    /** JSON-RPC 요청 본문. */
    public String body(String method, Object params) {
        return JSON.writeValueAsString(args("jsonrpc", "2.0", "id", ids.incrementAndGet(), "method", method,
                "params", params));
    }

    /** JSON-RPC 요청 → result. HTTP 200이 아니거나 JSON-RPC 오류면 AssertionError. */
    public JsonNode request(String method, Object params) throws IOException, InterruptedException {
        HttpResponse<String> res = post(uri, body(method, params), "Authorization", "Bearer " + token);
        if (res.statusCode() != 200) {
            throw new AssertionError("HTTP " + res.statusCode() + ": " + res.body());
        }
        JsonNode node = JSON.readTree(res.body());
        if (node.has("error")) {
            throw new AssertionError("JSON-RPC 오류: " + node.get("error"));
        }
        return node.get("result");
    }

    public JsonNode initialize() throws IOException, InterruptedException {
        return request("initialize", args("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                "clientInfo", args("name", "mcp-test", "version", "1.0")));
    }

    /** tools/call 결과 (content, structuredContent, isError). */
    public JsonNode call(String tool, Map<String, Object> arguments) throws IOException, InterruptedException {
        return request("tools/call", args("name", tool, "arguments", arguments));
    }

    /** 성공 결과의 structuredContent. 텍스트 콘텐츠가 같은 내용의 JSON인지도 확인한다. */
    public JsonNode ok(String tool, Map<String, Object> arguments) throws IOException, InterruptedException {
        JsonNode result = call(tool, arguments);
        if (result.path("isError").asBoolean(false)) {
            throw new AssertionError(tool + " 실패: " + result);
        }
        JsonNode structured = result.get("structuredContent");
        JsonNode text = JSON.readTree(result.get("content").get(0).get("text").asString());
        if (!text.equals(structured)) {
            throw new AssertionError("텍스트와 structuredContent가 다릅니다: " + result);
        }
        return structured;
    }

    /** 오류 결과의 error 객체 (code, message). 성공이면 AssertionError. */
    public JsonNode error(String tool, Map<String, Object> arguments) throws IOException, InterruptedException {
        JsonNode result = call(tool, arguments);
        if (!result.path("isError").asBoolean(false)) {
            throw new AssertionError(tool + "가 오류가 아닙니다: " + result);
        }
        return JSON.readTree(result.get("content").get(0).get("text").asString()).get("error");
    }
}
