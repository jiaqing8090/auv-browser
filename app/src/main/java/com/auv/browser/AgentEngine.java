package com.auv.browser;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Build;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 会动手的 Agent：读写当前网页、调 MCP 工具、生图，循环执行到任务结束。 */
final class AgentEngine {
  interface Sink {
    void line(String kind, String text);
    void image(String path);
    void finished();
    void failed(String message);
    void toast(String message);
  }

  private static final int MAX_STEPS = 16;

  private final MainActivity app;
  private final Sink sink;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final JSONArray history = new JSONArray();
  private final List<McpHub.Server> servers = new ArrayList<>();
  private final Map<String, ServiceClient.Mcp> live = new LinkedHashMap<>();
  private final Map<String, String[]> mcpRoute = new LinkedHashMap<>();
  private volatile boolean stopped;

  boolean webEnabled = true;
  boolean mcpEnabled = true;

  AgentEngine(MainActivity app, Sink sink) {
    this.app = app;
    this.sink = sink;
  }

  void stop() {
    stopped = true;
  }

  void reset() {
    history.length();
    try { history.clear(); } catch (Exception ignored) {}
  }

  void submit(String text) {
    stopped = false;
    worker.submit(() -> {
      try {
        runLoop(text);
      } catch (Exception e) {
        sink.failed(friendly(e));
      }
    });
  }

  private static String friendly(Exception e) {
    if (e instanceof java.net.SocketTimeoutException) return "连接或响应超时";
    if (e instanceof java.net.UnknownHostException) return "解析不到服务地址";
    if (e instanceof javax.net.ssl.SSLException) return "HTTPS 握手失败，检查服务证书";
    String m = e.getMessage();
    return m == null || m.isEmpty() ? "执行中断" : m;
  }

  private void runLoop(String text) throws Exception {
    String base = app.prefs.getString("ai.url", "");
    String model = app.prefs.getString("ai.model", "");
    if (base.isEmpty() || model.isEmpty()) {
      sink.failed("先在设置里填好 AI 服务地址和模型");
      return;
    }
    String token = "";
    try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}

    JSONArray tools = new JSONArray();
    buildBuiltin(tools);
    if (mcpEnabled) attachMcp(tools);

    JSONArray messages = new JSONArray();
    messages.put(new JSONObject().put("role", "system").put("content", systemPrompt()));
    for (int i = 0; i < history.length(); i++) messages.put(history.getJSONObject(i));
    messages.put(new JSONObject().put("role", "user").put("content", text));

    for (int step = 0; step < MAX_STEPS; step++) {
      if (stopped) { sink.line("warn", "已停止"); sink.finished(); return; }
      JSONObject message = ServiceClient.chatTools(base, token, model, messages, tools);
      String content = message.optString("content", "");
      JSONArray calls = message.optJSONArray("tool_calls");

      if (content != null && !content.trim().isEmpty()) sink.line("ai", content.trim());
      if (calls == null || calls.length() == 0) {
        if (content != null && !content.trim().isEmpty()) {
          history.put(new JSONObject().put("role", "user").put("content", text));
          history.put(new JSONObject().put("role", "assistant").put("content", content.trim()));
          while (history.length() > 10) {
            history.remove(0);
            if (history.length() > 0) history.remove(0);
          }
        }
        sink.finished();
        return;
      }

      messages.put(message);
      for (int i = 0; i < calls.length(); i++) {
        if (stopped) { sink.line("warn", "已停止"); sink.finished(); return; }
        JSONObject call = calls.getJSONObject(i);
        String id = call.optString("id", "call" + i);
        JSONObject fn = call.optJSONObject("function");
        if (fn == null) continue;
        String name = fn.optString("name", "");
        String raw = fn.optString("arguments", "{}");
        sink.line("tool", describe(name, raw));
        String result;
        try {
          result = runTool(name, new JSONObject(raw == null || raw.trim().isEmpty() ? "{}" : raw));
        } catch (Exception e) {
          result = "执行失败：" + friendly(e);
        }
        if (result.length() > 6000) result = result.substring(0, 6000) + "\n…（已截断）";
        sink.line("result", clip(result, 320));
        messages.put(new JSONObject().put("role", "tool").put("tool_call_id", id)
            .put("name", name).put("content", result));
      }
    }
    sink.line("warn", "达到单轮动作上限，先停下。可以继续说“继续”。");
    sink.finished();
  }

  private static String clip(String s, int n) {
    String flat = s.replace('\n', ' ').trim();
    return flat.length() <= n ? flat : flat.substring(0, n) + "…";
  }

  private String systemPrompt() {
    return "你是 auv 浏览器内的执行型助手，能直接操作当前网页，而不是只给建议。\n"
        + "工作方式：\n"
        + "1. 先观察再动手：用 read_page 看正文、用 find 定位可点元素拿到准确 selector。\n"
        + "2. 一次做一到两步，做完用 read_page 或 js 确认结果，再决定下一步。\n"
        + "3. 用户让写文章/排版：先读清编辑器结构（contenteditable 或 textarea），再用 fill 写入，最后确认。\n"
        + "4. 用户让签到/打卡/领取：打开站点，find 出签到类按钮，click，再读页面确认成功文案。\n"
        + "5. 用户要图片：调用 image_generate，成功后告诉用户图片已生成并展示。\n"
        + "6. 名称以 mcp_ 开头的工具来自已连接的 MCP 服务，可直接调用。\n"
        + "7. 全部完成后用中文简述做了什么、结果如何，不要复述工具细节。\n"
        + (webEnabled ? "" : "本轮禁止改动网页，只能回答问题。\n");
  }

  // ---------- 工具定义 ----------

  private void buildBuiltin(JSONArray out) throws Exception {
    if (webEnabled) {
      add(out, "navigate", "打开网址，支持 http/https", obj("url", "string", "完整网址"));
      add(out, "open_tab", "在新标签打开网址", obj("url", "string", "完整网址"));
      add(out, "read_page", "读取当前页可见正文", obj("max_chars", "integer", "最多字符数，默认 6000"));
      add(out, "read_html", "读取当前页或某元素的 HTML", two("selector", "string", "CSS 选择器，可留空", "max_chars", "integer", "最多字符数，默认 4000"));
      add(out, "find", "按文字搜索页面上的可交互元素，返回 selector", obj("text", "string", "要查找的文字"));
      add(out, "click", "点击 CSS 选择器命中的元素", obj("selector", "string", "CSS 选择器"));
      add(out, "click_text", "点击文字匹配的元素（找不到再退化为包含匹配）", obj("text", "string", "元素上的文字"));
      add(out, "fill", "向输入框或 contenteditable 写入文字，可顺带提交", three("selector", "string", "CSS 选择器", "text", "string", "要写入的内容", "submit", "boolean", "写完是否提交"));
      add(out, "scroll", "滚动页面", two("direction", "string", "up 或 down", "times", "integer", "滚动几次，默认 1"));
      add(out, "js", "在当前页执行 JavaScript 并返回结果", obj("code", "string", "JS 代码，最后一句是返回值"));
      add(out, "page_action", "导航控制", obj("action", "string", "back / forward / reload"));
      add(out, "wait", "等待页面加载或指定秒数", obj("seconds", "number", "等待秒数，默认 1.5"));
      add(out, "screenshot", "截取当前网页画面", new JSONObject().put("type", "object").put("properties", new JSONObject()));
      add(out, "current_url", "读取当前网址与标题", new JSONObject().put("type", "object").put("properties", new JSONObject()));
    }
    add(out, "image_generate", "用图像模型生成图片并保存到本机", two("prompt", "string", "画面描述", "size", "string", "尺寸如 1024x1024，可留空"));
    add(out, "save_text", "把文本保存成文件（适合文章/表格）", two("filename", "string", "文件名", "content", "string", "文件内容"));
    add(out, "clipboard_write", "把文字放进系统剪贴板", obj("text", "string", "文字"));
    add(out, "notify", "在界面上提示用户一句话", obj("text", "string", "提示内容"));
  }

  private void attachMcp(JSONArray out) {
    servers.clear();
    servers.addAll(McpHub.load(app.prefs));
    live.clear();
    mcpRoute.clear();
    for (McpHub.Server server : servers) {
      if (!server.enabled) continue;
      try {
        ServiceClient.Mcp connection = new ServiceClient.Mcp(server.url, server.token);
        connection.connect();
        live.put(server.name, connection);
        JSONObject result = connection.call("tools/list", new JSONObject());
        JSONArray tools = result.optJSONArray("tools");
        int count = 0;
        for (int i = 0; tools != null && i < tools.length() && count < 40; i++) {
          JSONObject tool = tools.optJSONObject(i);
          if (tool == null) continue;
          String raw = tool.optString("name", "");
          if (raw.isEmpty()) continue;
          String alias = ("mcp_" + server.slug() + "_" + raw).replaceAll("[^A-Za-z0-9_]", "_");
          if (alias.length() > 60) alias = alias.substring(0, 60);
          JSONObject params = tool.optJSONObject("inputSchema");
          if (params == null) params = new JSONObject().put("type", "object").put("properties", new JSONObject());
          JSONObject fn = new JSONObject().put("name", alias)
              .put("description", clip(tool.optString("description", raw), 200))
              .put("parameters", params);
          out.put(new JSONObject().put("type", "function").put("function", fn));
          mcpRoute.put(alias, new String[]{server.name, raw});
          count++;
        }
        sink.line("info", "MCP " + server.name + " 已就绪，工具 " + count + " 个");
      } catch (Exception e) {
        sink.line("warn", "MCP " + server.name + " 连接失败：" + friendly(e));
      }
    }
  }

  private static JSONObject obj(String k, String t, String d) throws Exception {
    JSONObject p = new JSONObject();
    p.put(k, new JSONObject().put("type", t).put("description", d));
    return new JSONObject().put("type", "object").put("properties", p).put("required", new JSONArray().put(k));
  }

  private static JSONObject two(String k1, String t1, String d1, String k2, String t2, String d2) throws Exception {
    JSONObject p = new JSONObject();
    p.put(k1, new JSONObject().put("type", t1).put("description", d1));
    p.put(k2, new JSONObject().put("type", t2).put("description", d2));
    return new JSONObject().put("type", "object").put("properties", p);
  }

  private static JSONObject three(String k1, String t1, String d1, String k2, String t2, String d2, String k3, String t3, String d3) throws Exception {
    JSONObject p = new JSONObject();
    p.put(k1, new JSONObject().put("type", t1).put("description", d1));
    p.put(k2, new JSONObject().put("type", t2).put("description", d2));
    p.put(k3, new JSONObject().put("type", t3).put("description", d3));
    return new JSONObject().put("type", "object").put("properties", p).put("required", new JSONArray().put(k1).put(k2));
  }

  private static void add(JSONArray out, String name, String description, JSONObject params) throws Exception {
    out.put(new JSONObject().put("type", "function").put("function",
        new JSONObject().put("name", name).put("description", description).put("parameters", params)));
  }

  private static String describe(String name, String raw) {
    String label = name.startsWith("mcp_") ? name : name;
    String flat = raw == null ? "" : raw.replace('\n', ' ');
    return label + "  " + clip(flat, 120);
  }

  // ---------- 执行 ----------

  private String runTool(String name, JSONObject a) throws Exception {
    if (name.startsWith("mcp_")) return callMcp(name, a);
    switch (name) {
      case "navigate": return navigate(a.getString("url"));
      case "open_tab": return openTab(a.getString("url"));
      case "read_page": return readPage(a.optInt("max_chars", 6000));
      case "read_html": return readHtml(a.optString("selector", ""), a.optInt("max_chars", 4000));
      case "find": return find(a.getString("text"));
      case "click": return click(a.getString("selector"));
      case "click_text": return clickText(a.getString("text"));
      case "fill": return fill(a.getString("selector"), a.optString("text", ""), a.optBoolean("submit", false));
      case "scroll": return scroll(a.optString("direction", "down"), a.optInt("times", 1));
      case "js": return text(eval(a.getString("code")));
      case "page_action": return pageAction(a.optString("action", "reload"));
      case "wait": return waitSeconds(a.optDouble("seconds", 1.5));
      case "screenshot": return screenshot();
      case "current_url": return text(eval("JSON.stringify({url:location.href,title:document.title})"));
      case "image_generate": return imageGenerate(a.getString("prompt"), a.optString("size", ""));
      case "save_text": return saveText(a.getString("filename"), a.optString("content", ""));
      case "clipboard_write": return clipboard(a.getString("text"));
      case "notify": sink.toast(a.optString("text", "")); return "已提示用户";
      default: return "未知工具：" + name;
    }
  }

  private String callMcp(String alias, JSONObject args) throws Exception {
    String[] route = mcpRoute.get(alias);
    if (route == null) return "这个 MCP 工具没有连接上";
    ServiceClient.Mcp connection = live.get(route[0]);
    if (connection == null) return "MCP " + route[0] + " 未连接";
    JSONObject result = connection.call("tools/call",
        new JSONObject().put("name", route[1]).put("arguments", args));
    return result.toString();
  }

  // ---------- WebView 原语 ----------

  String eval(String code) throws Exception {
    final CountDownLatch latch = new CountDownLatch(1);
    final String[] out = new String[1];
    app.runOnUiThread(() -> {
      WebView view = app.web;
      if (view == null) { latch.countDown(); return; }
      try {
        view.evaluateJavascript(code, value -> { out[0] = value; latch.countDown(); });
      } catch (Exception e) {
        latch.countDown();
      }
    });
    if (!latch.await(25, TimeUnit.SECONDS)) throw new java.io.IOException("网页响应超时");
    return out[0] == null ? "null" : out[0];
  }

  static String text(String json) {
    if (json == null || json.equals("null")) return "";
    try {
      Object value = new JSONTokener(json).nextValue();
      if (value == null) return "";
      if (value instanceof String) return (String) value;
      return String.valueOf(value);
    } catch (Exception e) {
      return json;
    }
  }

  private String navigate(String url) throws Exception {
    if (!(url.startsWith("http://") || url.startsWith("https://"))) return "只接受 http/https 网址";
    app.runOnUiThread(() -> app.web.loadUrl(url));
    return waitLoad(22000) ? "已打开 " + url + "\n标题：" + text(eval("document.title")) : "页面加载较慢，已继续";
  }

  private String openTab(String url) throws Exception {
    app.runOnUiThread(() -> app.newTab(url));
    Thread.sleep(900);
    return "已在新标签打开 " + url;
  }

  private boolean waitLoad(long millis) throws Exception {
    Thread.sleep(400);
    long end = System.currentTimeMillis() + millis;
    while (System.currentTimeMillis() < end) {
      if ("complete".equals(text(eval("document.readyState")))) {
        Thread.sleep(300);
        return true;
      }
      Thread.sleep(350);
    }
    return false;
  }

  private String readPage(int max) throws Exception {
    String js = "(()=>{const n=document.querySelector('article,main')||document.body;"
        + "const t=(n.innerText||'').replace(/\\n{3,}/g,'\\n\\n').trim();"
        + "return t.slice(0," + Math.max(200, max) + ")})()";
    String out = text(eval(js));
    return out.isEmpty() ? "页面没有可读正文" : out;
  }

  private String readHtml(String selector, int max) throws Exception {
    String js = "(()=>{const e=" + (selector.isEmpty() ? "document.documentElement" : "document.querySelector(" + JSONObject.quote(selector) + ")")
        + ";if(!e)return 'NOT_FOUND';return e.outerHTML.slice(0," + Math.max(200, max) + ")})()";
    return text(eval(js));
  }

  private String find(String needle) throws Exception {
    String js = "(()=>{const t=" + JSONObject.quote(needle) + ".toLowerCase();const out=[];"
        + "const path=e=>{if(e.id)return '#'+CSS.escape(e.id);let p=[],n=e;"
        + "while(n&&n.nodeType===1&&p.length<4){let s=n.tagName.toLowerCase();"
        + "if(n.className&&typeof n.className==='string'){const c=n.className.trim().split(/\\s+/).slice(0,2).join('.');if(c)s+='.'+c;}"
        + "p.unshift(s);n=n.parentElement;}return p.join(' > ');};"
        + "document.querySelectorAll('a,button,input,textarea,select,[role=button],[contenteditable=true],[onclick]').forEach(e=>{"
        + "if(out.length>=12)return;const v=((e.innerText||e.value||e.placeholder||e.getAttribute('aria-label')||e.title||'')+'').trim();"
        + "if(!v||!v.toLowerCase().includes(t))return;"
        + "out.push({text:v.slice(0,50),tag:e.tagName.toLowerCase(),selector:path(e)});});"
        + "return JSON.stringify(out)})()";
    String raw = text(eval(js));
    return raw.isEmpty() || raw.equals("[]") ? "没有找到包含“" + needle + "”的可交互元素" : raw;
  }

  private String click(String selector) throws Exception {
    String js = "(()=>{const e=document.querySelector(" + JSONObject.quote(selector) + ");if(!e)return 'NOT_FOUND';"
        + "e.scrollIntoView({block:'center',inline:'center'});e.focus&&e.focus();e.click();"
        + "const r=e.getBoundingClientRect();return 'OK '+Math.round(r.top)})()";
    String out = text(eval(js));
    if (out.startsWith("NOT_FOUND")) return "选择器没命中元素：" + selector;
    Thread.sleep(600);
    return "已点击 " + selector;
  }

  private String clickText(String needle) throws Exception {
    String js = "(()=>{const t=" + JSONObject.quote(needle) + ";const t2=t.toLowerCase();"
        + "const list=[...document.querySelectorAll('a,button,[role=button],[onclick],input[type=submit],input[type=button]')];"
        + "let hit=list.find(e=>((e.innerText||e.value||'')+'').trim()===t);"
        + "if(!hit)hit=list.find(e=>((e.innerText||e.value||'')+'').trim().toLowerCase().includes(t2));"
        + "if(!hit)return 'NOT_FOUND';hit.scrollIntoView({block:'center'});hit.click();return 'OK'})()";
    String out = text(eval(js));
    if (out.startsWith("NOT_FOUND")) return "没有找到文字为“" + needle + "”的按钮";
    Thread.sleep(600);
    return "已点击“" + needle + "”";
  }

  private String fill(String selector, String value, boolean submit) throws Exception {
    String js = "(()=>{const e=document.querySelector(" + JSONObject.quote(selector) + ");if(!e)return 'NOT_FOUND';"
        + "e.focus();const v=" + JSONObject.quote(value) + ";"
        + "if(e.isContentEditable){e.innerHTML='';e.textContent=v;}"
        + "else{const p=e instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
        + "const d=Object.getOwnPropertyDescriptor(p,'value');if(d&&d.set)d.set.call(e,v);else e.value=v;}"
        + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));"
        + (submit ? "if(e.form){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}"
            + "else{e.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,which:13,bubbles:true}));}" : "")
        + "return 'OK'})()";
    String out = text(eval(js));
    if (out.startsWith("NOT_FOUND")) return "选择器没命中输入框：" + selector;
    Thread.sleep(submit ? 900 : 300);
    return "已写入 " + value.length() + " 字" + (submit ? "并提交" : "");
  }

  private String scroll(String direction, int times) throws Exception {
    int n = Math.max(1, Math.min(6, times));
    String step = "up".equalsIgnoreCase(direction) ? "-" : "";
    eval("(()=>{window.scrollBy(0," + step + "Math.round(innerHeight*0.85*" + n + "));return 'OK'})()");
    Thread.sleep(400);
    return "已" + ("up".equalsIgnoreCase(direction) ? "向上" : "向下") + "滚动";
  }

  private String pageAction(String action) throws Exception {
    if ("back".equalsIgnoreCase(action)) {
      app.runOnUiThread(() -> { if (app.web.canGoBack()) app.web.goBack(); });
      waitLoad(12000);
      return "已后退";
    }
    if ("forward".equalsIgnoreCase(action)) {
      app.runOnUiThread(() -> { if (app.web.canGoForward()) app.web.goForward(); });
      waitLoad(12000);
      return "已前进";
    }
    app.runOnUiThread(() -> app.web.reload());
    waitLoad(15000);
    return "已刷新";
  }

  private String waitSeconds(double seconds) throws Exception {
    long ms = (long) (Math.max(0.2, Math.min(30, seconds)) * 1000);
    Thread.sleep(ms);
    return "已等待 " + (ms / 1000.0) + " 秒";
  }

  private String screenshot() throws Exception {
    final CountDownLatch latch = new CountDownLatch(1);
    final Bitmap[] shot = new Bitmap[1];
    app.runOnUiThread(() -> {
      try {
        WebView view = app.web;
        if (view != null && view.getWidth() > 0) {
          Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
          view.draw(new Canvas(bitmap));
          shot[0] = bitmap;
        }
      } catch (Exception ignored) {
      }
      latch.countDown();
    });
    latch.await(15, TimeUnit.SECONDS);
    if (shot[0] == null) return "截图失败";
    File file = new File(shotsDir(), "shot-" + System.currentTimeMillis() + ".png");
    try (OutputStream out = new FileOutputStream(file)) {
      shot[0].compress(Bitmap.CompressFormat.PNG, 92, out);
    }
    shot[0].recycle();
    sink.image(file.getAbsolutePath());
    return "已截图并显示：" + file.getAbsolutePath();
  }

  private File shotsDir() {
    File base = app.getExternalFilesDir(null);
    if (base == null) base = app.getFilesDir();
    File dir = new File(base, "shots");
    if (!dir.exists()) dir.mkdirs();
    return dir;
  }

  private String imageGenerate(String prompt, String size) throws Exception {
    String base = app.prefs.getString("ai.url", "");
    String model = app.prefs.getString("ai.image.model", "");
    if (model.isEmpty()) model = "gpt-image-1";
    String token = "";
    try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}
    sink.line("info", "生成图片中：" + clip(prompt, 60));
    JSONObject data = ServiceClient.image(base, token, model, prompt, size);
    File file = new File(shotsDir(), "gen-" + System.currentTimeMillis() + ".png");
    String url = data.optString("url", "");
    if (!url.isEmpty()) {
      downloadTo(url, file);
    } else {
      String b64 = data.optString("b64_json", "");
      if (b64.isEmpty()) return "服务没有返回图片内容";
      byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
      try (OutputStream out = new FileOutputStream(file)) { out.write(bytes); }
    }
    sink.image(file.getAbsolutePath());
    return "图片已生成并显示：" + file.getAbsolutePath();
  }

  private void downloadTo(String url, File file) throws Exception {
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    connection.setConnectTimeout(15000);
    connection.setReadTimeout(60000);
    try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(file)) {
      byte[] buffer = new byte[16384];
      int read;
      while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
    } finally {
      connection.disconnect();
    }
  }

  private String saveText(String filename, String content) throws Exception {
    String name = filename.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    if (name.isEmpty()) name = "auv-" + System.currentTimeMillis() + ".txt";
    File base = app.getExternalFilesDir(null);
    if (base == null) base = app.getFilesDir();
    File dir = new File(base, "docs");
    if (!dir.exists()) dir.mkdirs();
    File file = new File(dir, name);
    try (OutputStream out = new FileOutputStream(file)) {
      out.write(content.getBytes("UTF-8"));
    }
    return "已保存：" + file.getAbsolutePath() + "（" + content.length() + " 字）";
  }

  private String clipboard(String value) {
    app.runOnUiThread(() -> {
      android.content.ClipboardManager manager = (android.content.ClipboardManager) app.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
      if (manager != null) manager.setPrimaryClip(android.content.ClipData.newPlainText("auv", value));
    });
    return "已复制 " + value.length() + " 字";
  }
}
