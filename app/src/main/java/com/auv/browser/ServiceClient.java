package com.auv.browser;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

final class ServiceClient {
    // MCP may run on a private LAN endpoint (for example 192.168.x.x).
    // Keep public AI endpoints HTTPS-only, but allow HTTP for private MCP hosts.
    static boolean https(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException e) { return false; }
    }

    static boolean mcpEndpoint(String value) {
        try {
            URI uri = URI.create(value);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) return false;
            if ("https".equalsIgnoreCase(uri.getScheme())) return true;
            if (!"http".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            if (host.equals("localhost") || host.equals("[::1]")) return true;
            if (!host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
            String[] octets = host.split("\\.");
            int first = Integer.parseInt(octets[0]);
            int second = Integer.parseInt(octets[1]);
            return first == 127 || first == 10 || (first == 192 && second == 168)
                    || (first == 172 && second >= 16 && second <= 31);
        } catch (IllegalArgumentException e) { return false; }
    }

    static String chat(String base, String token, String model, JSONArray turns) throws Exception {
        if (URI.create(base).getRawQuery() != null) throw new IOException("AI 基础地址不能带查询参数");
        JSONObject body = new JSONObject().put("model", model).put("messages", turns);
        return request(base.replaceAll("/+$", "") + "/chat/completions", token, body, null, null)
                .getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
    }

    /** 拉取服务商的模型列表：GET /models。 */
    static JSONArray models(String base, String token) throws Exception {
        if (URI.create(base).getRawQuery() != null) throw new IOException("AI 基础地址不能带查询参数");
        JSONObject response = request(base.replaceAll("/+$", "") + "/models", token, null, null, null);
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        collect(ids, response.optJSONArray("data"));
        collect(ids, response.optJSONArray("models"));
        if (ids.isEmpty()) collect(ids, response.optJSONArray("result"));
        java.util.ArrayList<String> sorted = new java.util.ArrayList<>(ids);
        java.util.Collections.sort(sorted, String.CASE_INSENSITIVE_ORDER);
        JSONArray out = new JSONArray();
        for (String id : sorted) out.put(id);
        return out;
    }

    private static void collect(java.util.Set<String> into, JSONArray array) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) {
                String plain = array.optString(i, "");
                if (!plain.isEmpty()) into.add(plain);
                continue;
            }
            String id = item.optString("id", "");
            if (id.isEmpty()) id = item.optString("name", "");
            if (!id.isEmpty()) into.add(id);
        }
    }

    /** 带 tools 的对话：返回 assistant message（可能含 tool_calls）。 */
    static JSONObject chatTools(String base, String token, String model, JSONArray messages, JSONArray tools) throws Exception {
        if (URI.create(base).getRawQuery() != null) throw new IOException("AI 基础地址不能带查询参数");
        JSONObject body = new JSONObject().put("model", model).put("messages", messages);
        if (tools != null && tools.length() > 0) body.put("tools", tools).put("tool_choice", "auto");
        return request(base.replaceAll("/+$", "") + "/chat/completions", token, body, null, null, 120000)
                .getJSONArray("choices").getJSONObject(0).getJSONObject("message");
    }

    /** 生图：把各种约定的回包统一成 {url} 或 {b64_json}。 */
    static JSONObject image(String base, String token, String model, String prompt, String size) throws Exception {
        String endpoint = base.replaceAll("/+$", "") + "/images/generations";
        JSONObject[] bodies = {
            new JSONObject().put("model", model).put("prompt", prompt).put("n", 1)
                .put("size", size == null || size.isEmpty() ? "1024x1024" : size),
            new JSONObject().put("model", model).put("input", prompt).put("n", 1),
            new JSONObject().put("model", model).put("prompt", prompt)
                .put("generation_config", new JSONObject().put("image_size", size == null || size.isEmpty() ? "1024x1024" : size)
                    .put("number_of_images", 1))
        };
        Exception last = null;
        for (JSONObject body : bodies) {
            try {
                return normalizeImage(request(endpoint, token, body, null, null, 180000));
            } catch (Exception e) {
                last = e;
                String m = e.getMessage();
                if (m != null && m.startsWith("HTTP 4")) continue;
                if (m != null && m.startsWith("HTTP 5")) continue;
                if (m != null && m.contains("没有返回图片")) continue;
                throw e;
            }
        }
        throw last == null ? new IOException("服务没有返回图片") : last;
    }

    /** 从任意常见形状里抠出 url 或 base64。 */
    static JSONObject normalizeImage(JSONObject response) throws Exception {
        JSONArray data = response.optJSONArray("data");
        JSONObject item = data != null && data.length() > 0 ? data.optJSONObject(0) : null;
        java.util.List<JSONObject> pools = new java.util.ArrayList<JSONObject>();
        if (item != null) pools.add(item);
        pools.add(response);
        JSONArray images = response.optJSONArray("images");
        if (images != null && images.length() > 0) pools.add(images.optJSONObject(0));
        JSONArray output = response.optJSONArray("output");
        if (output != null && output.length() > 0) pools.add(output.optJSONObject(0));
        for (JSONObject pool : pools) {
            if (pool == null) continue;
            for (String key : new String[]{"url", "b64_json", "b64", "image", "image_base64", "base64"}) {
                String v = pool.optString(key, "");
                if (v.isEmpty()) continue;
                if (v.startsWith("data:image")) v = v.substring(v.indexOf(',') + 1);
                if (v.startsWith("http")) return new JSONObject().put("url", v);
                return new JSONObject().put("b64_json", v);
            }
        }
        throw new IOException("服务没有返回图片：" + clip(response.toString()));
    }

    private static String clip(String s) {
        return s == null ? "" : (s.length() > 200 ? s.substring(0, 200) + "…" : s);
    }

    /** 读错误响应体，把服务商返回的 message 抠出来，方便定位。 */
    private static String detail(HttpURLConnection connection) {
        try (InputStream err = connection.getErrorStream()) {
            if (err == null) return "";
            BufferedReader reader = new BufferedReader(new InputStreamReader(err, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null && sb.length() < 800) sb.append(line);
            String body = sb.toString().trim();
            if (body.isEmpty()) return "";
            String msg = body;
            try {
                JSONObject json = new JSONObject(body);
                JSONObject error = json.optJSONObject("error");
                if (error != null) msg = error.optString("message", error.toString());
                else msg = json.optString("message", body);
            } catch (Exception ignored) {}
            return "：" + clip(msg);
        } catch (Exception e) {
            return "";
        }
    }

    /** 提交视频生成任务，返回任务 id（各家字段名不一，统一成 task_id）。 */
    static JSONObject videoCreate(String base, String token, String model, String prompt, String size, String seconds) throws Exception {
        String root = base.replaceAll("/+$", "");
        JSONObject body = new JSONObject().put("model", model).put("prompt", prompt);
        if (size != null && !size.isEmpty()) body.put("size", size);
        if (seconds != null && !seconds.isEmpty()) body.put("seconds", seconds);
        JSONObject response = request(root + "/videos", token, body, null, null, 120000);
        String id = firstString(response, "id", "task_id", "taskId", "request_id", "job_id");
        if (id.isEmpty()) {
            JSONObject data = response.optJSONObject("data");
            if (data != null) id = firstString(data, "id", "task_id", "taskId", "request_id");
        }
        if (id.isEmpty()) throw new IOException("视频接口没有返回任务 id：" + clip(response.toString()));
        return new JSONObject().put("task_id", id);
    }

    /** 查视频任务状态，返回 {status, url, b64_json, raw}。status 归一为 done/failed/running。 */
    static JSONObject videoQuery(String base, String token, String taskId) throws Exception {
        String root = base.replaceAll("/+$", "");
        JSONObject response = request(root + "/videos/" + taskId, token, null, null, null, 60000);
        JSONObject data = response.optJSONObject("data");
        JSONObject src = data != null ? data : response;
        String rawStatus = firstString(src, "status", "state", "task_status");
        if (rawStatus.isEmpty()) rawStatus = firstString(response, "status", "state");
        String status = normalizeStatus(rawStatus);
        String url = "";
        try {
            JSONObject media = normalizeImage(src);
            url = media.optString("url", "");
            if (url.isEmpty()) url = media.optString("b64_json", "");
        } catch (Exception ignored) {
            url = firstString(src, "video_url", "url", "videoUrl", "output_url");
        }
        return new JSONObject().put("status", status).put("url", url).put("raw_status", rawStatus);
    }

    private static String normalizeStatus(String s) {
        String v = s == null ? "" : s.toLowerCase();
        if (v.contains("succeed") || v.contains("success") || v.contains("done") || v.contains("complete") || "finished".equals(v)) return "done";
        if (v.contains("fail") || v.contains("error") || v.contains("cancel")) return "failed";
        return "running";
    }

    private static String firstString(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            String v = o.optString(k, "");
            if (!v.isEmpty() && !"null".equals(v)) return v;
        }
        return "";
    }

    static final class Mcp {
        String endpoint;
        final String token;
        String session;
        String protocol;
        int id;

        Mcp(String endpoint, String token) { this.endpoint = endpoint; this.token = token; }

        void connect() throws Exception {
            Exception last = null;
            for (String candidate : endpointCandidates(endpoint)) {
                this.endpoint = candidate;
                try {
                    JSONObject result = call("initialize", new JSONObject().put("protocolVersion", "2025-11-25")
                            .put("capabilities", new JSONObject())
                            .put("clientInfo", new JSONObject().put("name", "auv").put("version", BuildConfig.VERSION_NAME)));
                    protocol = result.optString("protocolVersion", "2025-11-25");
                    request(candidate, token, new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), this, null);
                    return;
                } catch (Exception e) {
                    last = e;
                }
            }
            throw last == null ? new IOException("MCP 连接失败") : last;
        }

        /** 用户可能只填了主机:端口，这里补齐常见端点路径。 */
        static java.util.List<String> endpointCandidates(String raw) {
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            String base = raw.trim();
            if (base.isEmpty()) return out;
            out.add(base);
            boolean hasPath = base.matches("^[a-zA-Z]+://[^/]+/.+");
            if (!hasPath) {
                String stem = base.replaceAll("/+$", "");
                out.add(stem + "/mcp");
                out.add(stem + "/mcp/");
                out.add(stem + "/message");
            }
            return out;
        }

        JSONObject call(String method, JSONObject params) throws Exception {
            int requestId = ++id;
            JSONObject response = request(this.endpoint, token, new JSONObject().put("jsonrpc", "2.0")
                    .put("id", requestId).put("method", method).put("params", params), this, requestId);
            if (response.has("error")) throw new IOException(response.getJSONObject("error").optString("message", "MCP 请求失败"));
            return response.getJSONObject("result");
        }
    }

    static JSONObject get(String endpoint) throws Exception {
        return request(endpoint, "", null, null, null);
    }

    /** 供 MediaClient 用的裸调用：任意路径、任意体。 */
    static JSONObject rawPost(String endpoint, String token, JSONObject body, int timeout) throws Exception {
        return request(endpoint, token, body, null, null, timeout);
    }

    static JSONObject rawGet(String endpoint, String token, int timeout) throws Exception {
        return request(endpoint, token, null, null, null, timeout);
    }

    private static JSONObject request(String endpoint, String token, JSONObject body, Mcp mcp, Integer id) throws Exception {
        return request(endpoint, token, body, mcp, id, 45000);
    }

    private static JSONObject request(String endpoint, String token, JSONObject body, Mcp mcp, Integer id, int readTimeout) throws Exception {
        if (mcp != null && !mcpEndpoint(endpoint))
            throw new IOException("只接受 HTTPS，或 http://localhost / 局域网 IP（如 http://192.168.1.5:8080/mcp）：" + endpoint);
        if (mcp == null && !https(endpoint))
            throw new IOException("请输入有效的 HTTPS 地址");
        HttpURLConnection connection = (HttpURLConnection) URI.create(endpoint).toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(readTimeout);
            connection.setRequestProperty("Accept", mcp == null ? "application/json" : "application/json, text/event-stream");
            if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
            if (mcp != null) {
                if (mcp.protocol != null) connection.setRequestProperty("MCP-Protocol-Version", mcp.protocol);
                if (mcp.session != null) connection.setRequestProperty("Mcp-Session-Id", mcp.session);
            }
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (java.io.OutputStream output = connection.getOutputStream()) {
                    output.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                if (mcp != null && (code == 401 || code == 403)) throw new IOException("HTTP " + code + "，请检查令牌及服务权限");
                if (mcp != null && (code == 404 || code == 405 || (code >= 300 && code < 400))) {
                    throw new IOException("HTTP " + code + "，请填写最终的 Streamable HTTP MCP 端点");
                }
                throw new IOException("HTTP " + code + detail(connection));
            }
            if (mcp != null) {
                String session = connection.getHeaderField("Mcp-Session-Id");
                if (session != null) mcp.session = session;
                if (id == null) return new JSONObject();
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder data = new StringBuilder();
                String type = connection.getContentType();
                boolean events = type != null && type.regionMatches(true,0,"text/event-stream",0,"text/event-stream".length());
                String line;
                int total = 0;
                while ((line = reader.readLine()) != null) {
                    total += line.length() + 1;
                    if (total > 2_000_000) throw new IOException("服务响应过大");
                    if (!events) data.append(line).append('\n');
                    else if (line.startsWith("data:")) data.append(line.substring(5)).append('\n');
                    else if (line.isEmpty() && data.length() > 0) {
                        JSONObject event = new JSONObject(data.toString());
                        if (event.optInt("id", -1) == id) return event;
                        data.setLength(0);
                    }
                }
                if (!events) return new JSONObject(data.toString());
                if (data.length() > 0) {
                    JSONObject event = new JSONObject(data.toString());
                    if (event.optInt("id", -1) == id) return event;
                }
                throw new IOException("MCP 响应流已关闭，未收到请求结果");
            }
        } finally { connection.disconnect(); }
    }
}
