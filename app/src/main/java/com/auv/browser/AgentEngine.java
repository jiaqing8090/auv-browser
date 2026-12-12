package com.auv.browser;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.PixelCopy;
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

/** 浏览器总管：看得见页面、按编号点击、自己验证结果、长任务接力。 */
final class AgentEngine {
  interface Sink {
    void line(String kind, String text);
    default void step(String text) {}
    void image(String path);
    default void video(String path) { image(path); }
    default void artifact(String name, String path, int size) {}
    void finished();
    void failed(String message);
    void toast(String message);
  }

  private static final int MAX_STEPS = 60;
  private static final int MAX_ROUNDS = 4;
  private static final int SOFT_LIMIT = 100;
  private static final int MAX_IMAGES = 2;

  private final MainActivity app;
  private final Sink sink;
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final JSONArray history = new JSONArray();
  private final List<McpHub.Server> servers = new ArrayList<>();
  private final Map<String, ServiceClient.Mcp> live = new LinkedHashMap<>();
  private final Map<String, String[]> mcpRoute = new LinkedHashMap<>();
  private final JSONArray todos = new JSONArray();
  private final JSONArray sandboxFiles = new JSONArray();
  private final List<File> sandboxArtifacts = new ArrayList<>();
  private volatile boolean stopped;

  boolean webEnabled = true;
  boolean mcpEnabled = true;
  boolean visionEnabled = true;
  boolean sandboxEnabled = false;
  String sandboxRuntime = "auto";

  AgentEngine(MainActivity app, Sink sink) {
    this.app = app;
    this.sink = sink;
  }

  static volatile AgentEngine current;

  static void requestStop() {
    AgentEngine engine = current;
    if (engine != null) engine.stop();
  }

  void stop() {
    stopped = true;
    AgentService.stop(app);
    sink.step("已停止");
  }

  void reset() {
    while (history.length() > 0) history.remove(0);
    while (todos.length() > 0) todos.remove(0);
  }

  void addSandboxFile(String name, byte[] data) throws Exception {
    if (data.length > 20 * 1024 * 1024 || sandboxFiles.length() >= 10) throw new IllegalArgumentException("最多 10 个文件，总大小 20 MB");
    int total = data.length;
    for (int i=0;i<sandboxFiles.length();i++) total += android.util.Base64.decode(sandboxFiles.getJSONObject(i).getString("data"), android.util.Base64.DEFAULT).length;
    if (total > 20 * 1024 * 1024) throw new IllegalArgumentException("附件总大小不能超过 20 MB");
    String safe = name == null ? "file" : name.replaceAll("[^A-Za-z0-9_.-]", "_");
    if (safe.isEmpty() || safe.equals(".") || safe.equals("..")) safe = "file";
    sandboxFiles.put(new JSONObject().put("name",safe).put("data",android.util.Base64.encodeToString(data,android.util.Base64.NO_WRAP)));
  }

  void clearSandboxFiles() { while (sandboxFiles.length() > 0) sandboxFiles.remove(0); }
  void clearSandboxArtifacts() { for (File f : sandboxArtifacts) try { f.delete(); } catch (Exception ignored) {} sandboxArtifacts.clear(); }
  boolean hasSandboxFiles() { return sandboxFiles.length() > 0; }
  int sandboxFileCount() { return sandboxFiles.length(); }

  void submit(String text) {
    stopped = false;
    worker.submit(() -> {
      try {
        runLoop(text);
      } catch (Exception e) {
        sink.failed(friendly(e));
        sink.step("失败");
      } finally {
        current = null;
        AgentService.stop(app);
      }
    });
  }

  private static String friendly(Exception e) {
    if (e instanceof java.net.SocketTimeoutException) return "连接或响应超时，换个小点的模型或稍后再试";
    if (e instanceof java.net.UnknownHostException) return "解析不到服务地址，检查 Base URL";
    if (e instanceof javax.net.ssl.SSLException) return "HTTPS 握手失败，检查证书或换 http";
    String m = e.getMessage();
    return m == null || m.isEmpty() ? "执行中断" : m;
  }

  // ---------- 主循环 ----------

  private static String shortName(String name) {
    if (name == null) return "";
    int cut = name.lastIndexOf('_');
    String tail = cut > 0 && name.startsWith("mcp_") ? name.substring(cut + 1) : name;
    return tail.length() > 18 ? tail.substring(0, 18) : tail;
  }

  private void runLoop(String text) throws Exception {
    String base = app.prefs.getString("ai.url", "");
    String model = app.prefs.getString("ai.model", "");
    if (base.isEmpty() || model.isEmpty()) {
      sink.failed("先在设置里填 AI 服务地址并选择模型");
      return;
    }
    String token = "";
    try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}

    JSONArray tools = new JSONArray();
    buildTools(tools);
    if (mcpEnabled) attachMcp(tools);
    if (Cloud.loggedIn(app) && sandboxEnabled) {
      JSONObject schema = two("code","string","代码内容","use_files","boolean","是否使用本轮对话框已附加文件");
      schema.put("properties",schema.getJSONObject("properties").put("runtime",new JSONObject().put("type","string").put("enum",new JSONArray().put("python").put("node").put("java").put("go").put("rust").put("php").put("android")).put("description","用户指定运行环境时必须使用该环境；否则按代码语言选择。打 APK 用 android（写 build.sh 或带 AndroidManifest.xml，系统会自动识别）")));
      schema.put("required",new JSONArray().put("code"));
      add(tools, "python_sandbox", "在用户隔离容器中运行代码，可选 python/node/java/go/rust/php/android。必须按代码语言明确传 runtime，不能假定未指定就是 Python。打 APK 用 android：写 build.sh 或提供 AndroidManifest.xml，系统自动识别并离线打包。只能读入已附加文件；产物写入 /out。必须先说明会执行的代码行为。",
          schema);
    }

    current = this;
    AgentService.start(app, "AI 正在分析…");
    sink.step("正在分析…");
    JSONArray messages = new JSONArray();
    messages.put(new JSONObject().put("role", "system").put("content", systemPrompt()));
    for (int i = 0; i < history.length(); i++) messages.put(history.getJSONObject(i));
    lastUserText = text;
    messages.put(new JSONObject().put("role", "user").put("content", text));

    int used = 0;
    for (int round = 0; round < MAX_ROUNDS && used < SOFT_LIMIT; round++) {
      used += runRound(base, token, model, tools, messages);
      if (stopped) { sink.line("warn", "已停止"); sink.step("已停止"); sink.finished(); return; }
      if (used <= 0) break;
      if (pendingTodos() == 0) break;
      sink.line("info", "已执行 " + used + " 步，还有 " + pendingTodos() + " 项没做完，继续");
      messages.put(new JSONObject().put("role", "user")
          .put("content", "继续完成剩下的任务项，不要重复已完成的步骤，也不要复述之前的清单。"));
    }
    if (used >= SOFT_LIMIT) sink.line("warn", "已累计 " + used + " 步，达到本次上限（" + SOFT_LIMIT + " 步）；说“继续”我就接着干");

    sink.step("完成");
    sink.finished();
  }

  private int pendingTodos() {
    int pending = 0;
    for (int i = 0; i < todos.length(); i++) {
      JSONObject todo = todos.optJSONObject(i);
      if (todo != null && !todo.optBoolean("done", false)) pending++;
    }
    return pending;
  }

  /** 跑一轮工具循环，返回是否还该继续。 */
  private int runRound(String base, String token, String model, JSONArray tools, JSONArray messages) throws Exception {
    int used = 0;
    for (int step = 0; step < MAX_STEPS; step++) {
      if (stopped) return used;
      JSONObject message;
      try {
        message = ServiceClient.chatTools(base, token, model, messages, tools);
      } catch (Exception e) {
        if (visionEnabled && hasImages(messages)) {
          stripImages(messages);
          visionEnabled = false;
          sink.line("warn", "当前模型不接受图片输入，已切成纯文本模式：靠 observe 的元素编号操作");
          message = ServiceClient.chatTools(base, token, model, messages, tools);
        } else {
          throw e;
        }
      }
      String content = message.optString("content", "");
      if ("null".equals(content.trim())) content = "";
      JSONArray calls = message.optJSONArray("tool_calls");
      if (!content.trim().isEmpty()) sink.line("ai", content.trim());
      if (calls == null || calls.length() == 0) {
        remember(content);
        return used;
      }
      messages.put(message);
      used++;
      for (int i = 0; i < calls.length(); i++) {
        if (stopped) return used;
        JSONObject call = calls.getJSONObject(i);
        String id = call.optString("id", "call" + step + "_" + i);
        JSONObject fn = call.optJSONObject("function");
        if (fn == null) continue;
        String name = fn.optString("name", "");
        String raw = fn.optString("arguments", "{}");
        sink.line("tool", describe(name, raw));
        sink.step("第 " + (step + 1) + " 步 · " + humanStep(name));
        String result;
        try {
          result = runTool(name, new JSONObject(raw == null || raw.trim().isEmpty() ? "{}" : raw));
        } catch (Exception e) {
          result = "执行失败：" + friendly(e);
        }
        if (result == null) result = "";
        if (name.startsWith("mcp_") && result.length() > 3500)
          result = result.substring(0, 3500) + "\n…（结果过长已截断，需要更多就用更精确的参数再查一次）";
        else if (result.length() > 9000) result = result.substring(0, 9000) + "\n…（已截断）";
        if (!"observe".equals(name) && !"read_page".equals(name)) sink.line("result", clip(result, 160));
        noteFailure(name, result);
        messages.put(new JSONObject().put("role", "tool").put("tool_call_id", id)
            .put("name", name).put("content", result));
        if (visionEnabled && wantsPicture(name)) attachPicture(messages);
        if (consecutiveFailures >= 3) {
          sink.line("warn", "连续 " + consecutiveFailures + " 次没成功，先停下来核对页面");
          messages.put(new JSONObject().put("role", "user").put("content",
              "你已经连续 " + consecutiveFailures + " 次没有实际效果。停止重试，先用 read_page 或 observe 看清现状，"
                  + "再换一个真正可行的办法；如果确实做不了，直接说明卡在哪。"));
          return used;
        }
      }
    }
    sink.line("warn", "这一轮跑满 " + MAX_STEPS + " 步，接着开下一轮");
    return used;
  }

  private int consecutiveFailures = 0;

  /** 记录失败次数，连续失败会触发换招。 */
  private void noteFailure(String name, String result) {
    if (result == null) { return; }
    boolean bad = result.startsWith("失败") || result.contains("执行失败") || result.contains("不存在")
        || result.contains("已失效") || result.contains("没命中") || result.contains("没找到")
        || result.contains("不是") || result.contains("字数没变化") || result.contains("MCP 返回错误");
    if (bad) consecutiveFailures++;
    else if (!"observe".equals(name) || result.contains("可编辑")) consecutiveFailures = 0;
  }

  private String lastUserText = "";

  private void remember(String content) {
    if (content == null || content.trim().isEmpty()) return;
    try {
      history.put(new JSONObject().put("role", "user").put("content", lastUserText));
      history.put(new JSONObject().put("role", "assistant").put("content", content.trim()));
      while (history.length() > 8) {
        history.remove(0);
        if (history.length() > 0) history.remove(0);
      }
    } catch (Exception ignored) {}
  }

  private boolean hasImages(JSONArray messages) {
    for (int i = 0; i < messages.length(); i++) {
      JSONObject message = messages.optJSONObject(i);
      if (message == null) continue;
      Object content = message.opt("content");
      if (!(content instanceof JSONArray)) continue;
      JSONArray parts = (JSONArray) content;
      for (int p = 0; p < parts.length(); p++) {
        JSONObject part = parts.optJSONObject(p);
        if (part != null && "image_url".equals(part.optString("type"))) return true;
      }
    }
    return false;
  }

  private void stripImages(JSONArray messages) {
    for (int i = messages.length() - 1; i >= 0; i--) {
      JSONObject message = messages.optJSONObject(i);
      if (message == null) continue;
      Object content = message.opt("content");
      if (content instanceof JSONArray) messages.remove(i);
    }
  }

  private static boolean wantsPicture(String tool) {
    return "observe".equals(tool) || "click_index".equals(tool) || "tap".equals(tool)
        || "navigate".equals(tool) || "insert_html".equals(tool);
  }

  /** 把当前画面作为图片消息追加，只保留最近两张。 */
  private void attachPicture(JSONArray messages) {
    try {
      String dataUrl = snapshotDataUrl();
      if (dataUrl == null) return;
      JSONArray content = new JSONArray();
      content.put(new JSONObject().put("type", "text").put("text", "（这是刚才操作后的页面画面）"));
      content.put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", dataUrl)));
      messages.put(new JSONObject().put("role", "user").put("content", content));
      trimImages(messages);
    } catch (Exception ignored) {}
  }

  private void trimImages(JSONArray messages) {
    int seen = 0;
    for (int i = messages.length() - 1; i >= 0; i--) {
      JSONObject message = messages.optJSONObject(i);
      if (message == null) continue;
      Object content = message.opt("content");
      if (!(content instanceof JSONArray)) continue;
      if (((JSONArray) content).length() == 0) continue;
      seen++;
      if (seen > MAX_IMAGES) messages.remove(i);
    }
  }

  private static String clip(String s, int n) {
    String flat = s == null ? "" : s.replace('\n', ' ').trim();
    return flat.length() <= n ? flat : flat.substring(0, n) + "…";
  }

  private String systemPrompt() {
    String remote = "";
    try { remote = Cloud.aiPrompt(app); } catch (Exception ignored) {}
    String core = "你是 auv 浏览器的总管，直接操作当前网页完成任务，不说空话。\n\n"
        + "工作循环（每一步都照做）：\n"
        + "1. observe —— 拿到页面快照：网址、标题、滚动位置、以及带编号 i 的可交互元素。\n"
        + "2. 从编号里挑目标，用 click_index / fill_index / tap 动手；编号比 CSS 选择器可靠。\n"
        + "3. 动手后再 observe 一次，确认页面真的变了；没变就换招（换元素、滚动找、等加载）。\n"
        + "4. 多步任务先用 todo_write 写清单，每完成一项用 todo_write 更新 done。\n\n"
        + "硬规矩：\n"
        + "· 不许假设成功。每次点击/输入后必须回读页面确认。\n"
        + "· 元素没出现就先 scroll 或 wait，再 observe。\n"
        + "· 写文章：先在 observe 里找标了 ★可编辑 的那一行，那个编号才是正文编辑器；拿别的编号写一定失败。\n"
        + "· 排版一律用 insert_html（传完整 HTML：<h2>段落标题</h2><p>正文</p><ul><li>条目</li></ul>），"
        + "不要用 fill_index 塞纯文本，也不要分很多次小段写。正文一次写完。\n"
        + "· 同一页连续两次 insert_html 失败或返回长度没变，就停下来用 read_page 看一眼页面实际长什么样，别再重复调。\n"
        + "· 表单提交后等加载完成再 observe。\n"
        + "· 遇到登录墙、验证码、付费墙：停下来说清楚卡在哪，不要瞎试。\n"
        + "· 需要图片时调用 image_generate，然后把结果路径告诉用户。\n"
        + "· 生图/生视频失败时，把工具返回里的真实报错（哪条路径、什么 HTTP 码、服务端说了什么）原样告诉用户，不要只说“接口不可用”。\n"
        + "· 名称以 mcp_ 开头的工具来自用户自己连接的 MCP 服务（比如手机上的 MT 管理器），可直接调用；"
        + "不知道参数就先调一次，返回结构会告诉你字段。\n"
        + "· python_sandbox 工具可选 python/node/java/go/rust/php 运行时。面板运行时选项为“自动”时，必须根据代码语言明确传 runtime；面板选了具体环境时必须使用所选 runtime，不能改用 Python。只在用户请求需要运行代码/处理已附加文件时调用；先简述代码用途。只有 use_files=true 时才读取本轮附件；输入只读，产物写 /out，完成后告知用户对话框里的保存按钮。\n"
        + "· MCP 返回的 JSON 是给你解析的数据，不要原样粘贴到回答里，只提炼结论。\n"
        + "· 每步只做一个动作，做完立刻看返回，再决定下一步。不要连续盲调同一个工具。\n"
        + "· 只用完成当前请求必需的工具有：用户没要求图片就不要 image_generate，没要求视频就不要 video_generate，没要求截图就不要 screenshot。\n"
        + "· 要视频就调 video_generate（文生视频），它会自己等出结果；等待期间不要重复提交同一个任务。\n"
        + "· 同一份任务清单不要输出第二遍；todo_write 只用一次写、之后只更新 done。\n"
        + "· 长任务可以一直做到 100 步，别做完一半就停；每完成一段先 todo_write 勾掉，再接下一段。\n\n"
        + "结束时用中文写三行以内：做了什么、结果如何、下一步建议。不要复述工具名，不要输出 null 或空行。\n"
        + (webEnabled ? "" : "本轮不允许改动网页，只能阅读和回答。\n");
    if (remote != null && !remote.trim().isEmpty()) {
      return remote.trim() + "\n\n" + core;
    }
    return core;
  }

  // ---------- 工具定义 ----------

  private void buildTools(JSONArray out) throws Exception {
    if (webEnabled) {
      add(out, "observe", "看当前页面：返回网址、标题、滚动位置和带编号的可交互元素清单。动手前后都要调用。",
          new JSONObject().put("type", "object").put("properties", new JSONObject()));
      add(out, "click_index", "按 observe 返回的编号点击元素（最可靠）",
          obj("i", "integer", "元素编号"));
      add(out, "tap", "按页面坐标做真实触摸点击，对付 canvas 或拖拽类控件",
          two("x", "integer", "页面横坐标", "y", "integer", "页面纵坐标"));
      add(out, "fill_index", "按编号往输入框写入文字，可提交",
          three("i", "integer", "元素编号", "text", "string", "要写的内容", "submit", "boolean", "是否回车提交"));
      add(out, "insert_html", "往富文本编辑器写入 HTML（加粗/标题/列表/段落），排版用这个",
          two("i", "integer", "编辑器元素编号", "html", "string", "要插入的 HTML"));
      add(out, "click", "按 CSS 选择器点击，编号点不到时的备选", obj("selector", "string", "CSS 选择器"));
      add(out, "click_text", "按文字找按钮并点击", obj("text", "string", "按钮上的文字"));
      add(out, "press_key", "给当前焦点元素发送按键，如 Enter / Escape / Tab",
          obj("key", "string", "按键名"));
      add(out, "scroll", "滚动页面找内容",
          two("direction", "string", "down / up / top / bottom", "times", "integer", "滚动几次，默认 1"));
      add(out, "navigate", "打开网址", obj("url", "string", "完整 http/https 网址"));
      add(out, "read_page", "读当前页正文长文本（写摘要、取素材时用）",
          obj("max_chars", "integer", "最多字符，默认 6000"));
      add(out, "js", "在页面执行 JS 并返回结果，处理特殊结构时用", obj("code", "string", "JS 代码，最后一句是返回值"));
      add(out, "page_action", "导航：back / forward / reload", obj("action", "string", "动作"));
      add(out, "wait", "等待秒数或等页面加载稳定", obj("seconds", "number", "等待秒数，默认 1.5"));
      add(out, "screenshot", "截当前画面并显示给用户看", new JSONObject().put("type", "object").put("properties", new JSONObject()));
      add(out, "current_url", "读当前网址和标题", new JSONObject().put("type", "object").put("properties", new JSONObject()));
    }
    add(out, "todo_write", "维护任务清单：items 为全部任务，done 为已完成的序号数组",
        two("items", "array", "任务文字数组", "done", "array", "已完成任务的序号数组，可留空"));
    add(out, "image_generate", "用图像模型生成图片并保存到本机",
        two("prompt", "string", "画面描述", "size", "string", "尺寸如 1024x1024，可留空"));
    add(out, "video_generate", "用视频模型生成短视频（文生视频），提交后自动等它出结果再显示",
        three("prompt", "string", "画面描述", "size", "string", "分辨率如 1280x720，可留空",
            "seconds", "string", "时长秒数如 5，可留空"));
    add(out, "save_text", "把文本保存成文件", two("filename", "string", "文件名", "content", "string", "内容"));
    add(out, "clipboard_write", "把文字放进系统剪贴板", obj("text", "string", "文字"));
    add(out, "notify", "在界面上提示用户一句话", obj("text", "string", "提示"));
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
        if (tools != null) cacheMcpTools(server, tools);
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
        sink.line("info", "MCP " + server.name + " 就绪 · " + count + " 个工具");
      } catch (Exception e) {
        sink.line("warn", "MCP " + server.name + " 连接失败：" + friendly(e)
            + "。检查 MT 里 MCP 服务是否「启动」，地址端口是否一致");
        attachCachedMcp(out, server);
      }
    }
  }

  private void attachCachedMcp(JSONArray out, McpHub.Server server) {
    try {
      JSONArray cached = new JSONArray(app.prefs.getString("mcp.cache." + server.slug(), "[]"));
      int count = 0;
      for (int i = 0; i < cached.length() && count < 40; i++) {
        JSONObject tool = cached.optJSONObject(i);
        if (tool == null) continue;
        String alias = ("mcp_" + server.slug() + "_" + tool.optString("name", ""))
            .replaceAll("[^A-Za-z0-9_]", "_");
        if (alias.length() > 60) alias = alias.substring(0, 60);
        JSONObject params = tool.optJSONObject("inputSchema");
        if (params == null) params = new JSONObject().put("type", "object").put("properties", new JSONObject());
        out.put(new JSONObject().put("type", "function").put("function",
            new JSONObject().put("name", alias).put("description", tool.optString("description", ""))
                .put("parameters", params)));
        mcpRoute.put(alias, new String[]{server.name, tool.optString("name", "")});
        count++;
      }
      if (count > 0) sink.line("info", "用 " + server.name + " 的缓存工具表（" + count + " 个），连上会刷新");
    } catch (Exception ignored) {}
  }

  private void cacheMcpTools(McpHub.Server server, JSONArray tools) {
    try {
      JSONArray slim = new JSONArray();
      for (int i = 0; i < tools.length(); i++) {
        JSONObject tool = tools.optJSONObject(i);
        if (tool == null) continue;
        slim.put(new JSONObject().put("name", tool.optString("name", ""))
            .put("description", clip(tool.optString("description", ""), 200))
            .put("inputSchema", tool.optJSONObject("inputSchema") == null
                ? new JSONObject().put("type", "object").put("properties", new JSONObject())
                : tool.optJSONObject("inputSchema")));
      }
      app.prefs.edit().putString("mcp.cache." + server.slug(), slim.toString()).apply();
    } catch (Exception ignored) {}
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
    return new JSONObject().put("type", "object").put("properties", p).put("required", new JSONArray().put(k1));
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

  private static String humanStep(String name) {
    switch (name) {
      case "observe": return "看页面元素";
      case "click_index": return "点击目标";
      case "fill_index": return "填写内容";
      case "insert_html": return "写正文";
      case "read_page": return "读页面正文";
      case "navigate": return "打开网址";
      case "scroll": return "滚动页面";
      case "wait": return "等页面加载";
      case "screenshot": return "截图";
      case "todo_write": return "更新清单";
      case "image_generate": return "生成图片";
      case "video_generate": return "生成视频";
      case "save_text": return "保存文件";
      case "press_key": return "按键";
      case "js": return "调整页面细节";
      case "tap": return "触摸点击";
      default:
        if (name.startsWith("mcp_")) return "查 APK 数据";
        return name;
    }
  }

  private static String describe(String name, String raw) {
    // Never dump article text, HTML, or MCP arguments into the visible trace.
    try {
      JSONObject a = new JSONObject(raw == null || raw.trim().isEmpty() ? "{}" : raw);
      if (a.has("html")) return "整理并写入正文（HTML，约 " + a.optString("html").length() + " 字符）";
      if (a.has("text")) return "填写内容（约 " + a.optString("text").length() + " 字）";
      if (name.startsWith("mcp_")) return "调用连接工具：" + shortName(name);
      StringBuilder b = new StringBuilder(name);
      if (a.has("i")) b.append(" · 元素 ").append(a.optInt("i"));
      if (a.has("url")) b.append(" · ").append(clip(a.optString("url"), 70));
      if (a.has("direction")) b.append(" · ").append(a.optString("direction"));
      return b.toString();
    } catch (Exception ignored) { return name; }
  }

  // ---------- 执行 ----------

  private String runTool(String name, JSONObject a) throws Exception {
    if (name.startsWith("mcp_")) return callMcp(name, a);
    switch (name) {
      case "observe": return observe();
      case "click_index": return clickIndex(a.optInt("i", -1));
      case "tap": return tap(a.optDouble("x", 0), a.optDouble("y", 0));
      case "fill_index": return fillIndex(a.optInt("i", -1), a.optString("text", ""), a.optBoolean("submit", false));
      case "insert_html": return insertHtml(a.optInt("i", -1), a.optString("html", ""));
      case "click": return click(a.getString("selector"));
      case "click_text": return clickText(a.getString("text"));
      case "press_key": return pressKey(a.optString("key", "Enter"));
      case "scroll": return scroll(a.optString("direction", "down"), a.optInt("times", 1));
      case "navigate": return navigate(a.getString("url"));
      case "read_page": return readPage(a.optInt("max_chars", 6000));
      case "js": return text(eval(a.getString("code")));
      case "page_action": return pageAction(a.optString("action", "reload"));
      case "wait": return waitSeconds(a.optDouble("seconds", 1.5));
      case "screenshot": return screenshot();
      case "current_url": return text(eval("JSON.stringify({url:location.href,title:document.title})"));
      case "todo_write": return todoWrite(a);
      case "image_generate": return imageGenerate(a.getString("prompt"), a.optString("size", ""));
      case "video_generate": return videoGenerate(a.getString("prompt"), a.optString("size", ""), a.optString("seconds", ""));
      case "save_text": return saveText(a.getString("filename"), a.optString("content", ""));
      case "python_sandbox": return pythonSandbox(a);
      case "clipboard_write": return clipboard(a.getString("text"));
      case "notify": sink.toast(a.optString("text", "")); return "已提示用户";
      default: return "未知工具：" + name;
    }
  }

  private String pythonSandbox(JSONObject args) throws Exception {
    if (!Cloud.loggedIn(app)) throw new IllegalStateException("请先登录 auv 账号");
    if (!sandboxEnabled) throw new IllegalStateException("请先勾选 AI 面板里的沙盒开关");
    JSONArray files = args.optBoolean("use_files",false) ? sandboxFiles : new JSONArray();
    if (files.length() > 0) sink.line("tool","将本轮选择的附件发送到登录账号隔离沙盒执行");
    String runtime = args.optString("runtime", "").trim();
    if (sandboxRuntime != null && !sandboxRuntime.equals("auto")) runtime = sandboxRuntime;
    if (runtime.isEmpty()) runtime = "auto";
    JSONObject result = SandboxClient.run(app,args.optString("code",""),files,runtime);
    JSONArray artifacts = result.optJSONArray("artifacts");
    if (artifacts != null) for (int i=0;i<artifacts.length();i++) {
      JSONObject item = artifacts.getJSONObject(i);
      byte[] data = android.util.Base64.decode(item.getString("data"),android.util.Base64.DEFAULT);
      File file = new File(app.getCacheDir(),"sandbox-" + System.currentTimeMillis() + "-" + item.getString("name"));
      try (OutputStream out = new FileOutputStream(file)) { out.write(data); }
      sandboxArtifacts.add(file);
      sink.artifact(item.getString("name"),file.getAbsolutePath(),data.length);
    }
    return "task_id=" + result.optString("task_id") + "\\nexit_code=" + result.optInt("exit_code")
        + "\\nstdout:\\n" + result.optString("stdout") + "\\nstderr:\\n" + result.optString("stderr")
        + "\\nartifacts=" + (artifacts == null ? 0 : artifacts.length());
  }

  private String callMcp(String alias, JSONObject args) throws Exception {
    String[] route = mcpRoute.get(alias);
    if (route == null) return "这个 MCP 工具没有连上";
    ServiceClient.Mcp connection = live.get(route[0]);
    if (connection == null) return "MCP " + route[0] + " 未连接";
    JSONObject raw = connection.call("tools/call",
        new JSONObject().put("name", route[1]).put("arguments", args));
    return unwrapMcp(raw);
  }

  /** 把 MCP 的 content[{type:text,text}] 拆成纯文本，图片附占位说明。 */
  static String unwrapMcp(JSONObject raw) throws Exception {
    if (raw == null) return "";
    if (!raw.has("content")) {
      JSONArray alt = raw.optJSONArray("results");
      if (alt != null && alt.length() > 0) return unwrapMcp(alt.optJSONObject(0));
      JSONObject altObj = raw.optJSONObject("result");
      if (altObj != null) return unwrapMcp(altObj);
      return raw.toString();
    }
    Object content = raw.opt("content");
    if (content instanceof String) return (String) content;
    if (!(content instanceof JSONArray)) return raw.toString();
    JSONArray items = (JSONArray) content;
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < items.length(); i++) {
      Object rawItem = items.opt(i);
      if (rawItem instanceof String) { sb.append(rawItem).append('\n'); continue; }
      JSONObject item = items.optJSONObject(i);
      if (item == null) continue;
      String type = item.optString("type", "text");
      if ("text".equals(type)) sb.append(item.optString("text", "")).append('\n');
      else if ("resource".equals(type)) sb.append("[resource] ").append(item.optString("text", item.toString())).append('\n');
      else if ("image".equals(type)) sb.append("[image 已返回，正文无法直接显示]\n");
      else sb.append('[').append(type).append("] ").append(item.toString()).append('\n');
    }
    String out = sb.toString().trim();
    if (raw.optBoolean("isError", false)) return "MCP 返回错误：" + out;
    return out.isEmpty() ? raw.toString() : out;
  }

  // ---------- 页面快照 ----------

  private static final String SNAPSHOT_JS =
      "(function(){var A=window.__auv=window.__auv||{};A.els=[];"
      + "function vis(e){try{var r=e.getBoundingClientRect();if(r.width<3||r.height<3)return false;"
      + "var s=getComputedStyle(e);if(s.visibility==='hidden'||s.display==='none'||s.opacity==='0')return false;"
      + "return r.bottom>-200&&r.top<innerHeight+600;}catch(x){return false;}}"
      + "function txt(e){return ((e.innerText||e.value||e.placeholder||e.getAttribute('aria-label')||e.title||e.name||'')+'').replace(/\\s+/g,' ').trim().slice(0,70);}"
      + "function scan(doc){var out=[];"
      + "var editSel='[contenteditable=true],[contenteditable=\"\"],[contenteditable=plaintext-only]';"
      + "var inputSel='input,textarea,select';"
      + "var clickSel='a,button,[role=button],[role=link],[role=tab],[role=checkbox],[role=menuitem],[onclick],[tabindex]';"
      + "function push(e,kind){if(A.els.length>=90)return;if(!vis(e))return;var t=txt(e);var tag=e.tagName.toLowerCase();"
      + "if(kind==='click'&&!t)return;var r=e.getBoundingClientRect();var idx=A.els.length;A.els.push(e);"
      + "out.push({i:idx,kind:kind,tag:tag,text:t,type:(e.type||''),"
      + "editable:!!(e.isContentEditable||e.tagName==='TEXTAREA'||e.tagName==='INPUT'),"
      + "len:((e.isContentEditable||e.tagName==='TEXTAREA')?((e.innerText||e.value||'').length):-1),"
      + "inView:(r.top>=0&&r.bottom<=innerHeight)});}"
      + "try{doc.querySelectorAll(editSel).forEach(function(e){push(e,'edit');});}catch(x){}"
      + "try{doc.querySelectorAll(inputSel).forEach(function(e){if(e.type==='hidden')return;push(e,'input');});}catch(x){}"
      + "try{doc.querySelectorAll(clickSel).forEach(function(e){if(e.isContentEditable)return;"
      + "var tag=e.tagName;if(tag==='INPUT'||tag==='TEXTAREA'||tag==='SELECT')return;push(e,'click');});}catch(x){}"
      + "return out;}"
      + "var els=scan(document);"
      + "try{document.querySelectorAll('iframe').forEach(function(f){try{if(f.contentDocument)els=els.concat(scan(f.contentDocument));}catch(x){}});}catch(x){}"
      + "var body=document.body||document.documentElement;"
      + "return JSON.stringify({url:location.href,title:document.title,scrollY:Math.round(scrollY||0),"
      + "pageH:body.scrollHeight,viewH:innerHeight,els:els});})()";

  private String observe() throws Exception {
    String raw = text(eval(SNAPSHOT_JS));
    if (raw.isEmpty()) return "页面还没准备好，等一下再 observe";
    JSONObject snapshot = new JSONObject(raw);
    JSONArray els = snapshot.optJSONArray("els");
    StringBuilder sb = new StringBuilder();
    sb.append("网址 ").append(snapshot.optString("url")).append('\n');
    sb.append("标题 ").append(snapshot.optString("title")).append('\n');
    sb.append("滚动 ").append(snapshot.optInt("scrollY")).append(" / 页高 ").append(snapshot.optInt("pageH"))
        .append(" / 视口 ").append(snapshot.optInt("viewH")).append('\n');
    if (els == null || els.length() == 0) {
      sb.append("没有可交互元素。可能需要滚动、等待加载，或页面在 iframe 里。");
    } else {
      int editables = 0;
      StringBuilder editBlock = new StringBuilder();
      StringBuilder otherBlock = new StringBuilder();
      for (int i = 0; i < els.length(); i++) {
        JSONObject el = els.getJSONObject(i);
        boolean editable = el.optBoolean("editable", false);
        StringBuilder line = new StringBuilder();
        line.append('[').append(el.optInt("i")).append("] ").append(el.optString("tag"));
        String type = el.optString("type");
        if (!type.isEmpty()) line.append('(').append(type).append(')');
        String text = el.optString("text");
        line.append(" \"").append(text.length() > 50 ? text.substring(0, 50) + "…" : text).append('"');
        if (!el.optBoolean("inView", true)) line.append(" （在视口外）");
        if (editable) {
          editables++;
          line.append(" ★可编辑，现有 ").append(el.optInt("len")).append(" 字 → 写正文只用这个编号");
          editBlock.append(line).append('\n');
        } else {
          otherBlock.append(line).append('\n');
        }
      }
      if (editables == 0) sb.append("注意：这一页没找到任何可编辑区域。正文编辑器可能还没渲染出来，先 wait 再 observe，或先点开「写新文章」。\n");
      sb.append("可交互元素：\n").append(editBlock).append(otherBlock);
    }
    return sb.toString();
  }

  private String clickIndex(int index) throws Exception {
    String js = "(function(i){var A=window.__auv;if(!A||!A.els||!A.els[i])return 'NO_ELEMENT';"
        + "var e=A.els[i];if(!e.isConnected)return 'STALE';"
        + "try{e.scrollIntoView({block:'center',inline:'center'});}catch(x){}"
        + "try{e.focus({preventScroll:true});}catch(x){}"
        + "var r=e.getBoundingClientRect();var cx=r.left+r.width/2,cy=r.top+r.height/2;"
        + "['pointerover','pointerenter','pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(t){"
        + "try{e.dispatchEvent(new (t.indexOf('pointer')===0?PointerEvent:MouseEvent)(t,{bubbles:true,cancelable:true,clientX:cx,clientY:cy,view:window}));}catch(x){}});"
        + "try{if(typeof e.click==='function')e.click();}catch(x){}"
        + "return 'OK';})(%d)";
    String out = text(eval(String.format(js, index)));
    if (out.startsWith("NO_ELEMENT")) return "编号 " + index + " 不存在，先 observe 重新取编号";
    if (out.startsWith("STALE")) return "编号 " + index + " 已失效（页面变了），重新 observe";
    Thread.sleep(700);
    waitSettle(2500);
    return "已点击 [" + index + "]，页面状态见下一条 observe";
  }

  private String tap(double pageX, double pageY) throws Exception {
    final float x = (float) pageX;
    final float y = (float) pageY;
    app.runOnUiThread(() -> {
      try {
        WebView view = app.web;
        float scale = view.getScale();
        float vx = x * scale;
        float vy = y * scale - view.getScrollY();
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, vx, vy, 0);
        view.dispatchTouchEvent(down);
        down.recycle();
        MotionEvent up = MotionEvent.obtain(now, now + 80, MotionEvent.ACTION_UP, vx, vy, 0);
        view.dispatchTouchEvent(up);
        up.recycle();
      } catch (Exception ignored) {}
    });
    Thread.sleep(700);
    return "已在 (" + (int) pageX + "," + (int) pageY + ") 触摸";
  }

  private String fillIndex(int index, String value, boolean submit) throws Exception {
    String js = "(function(i,v,s){var A=window.__auv;if(!A||!A.els||!A.els[i])return 'NO_ELEMENT';"
        + "var e=A.els[i];if(!e.isConnected)return 'STALE';"
        + "try{e.scrollIntoView({block:'center'});}catch(x){}"
        + "try{e.focus();}catch(x){}"
        + "var p=e instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:(e instanceof HTMLInputElement?HTMLInputElement.prototype:null);"
        + "if(p){var d=Object.getOwnPropertyDescriptor(p,'value');if(d&&d.set)d.set.call(e,v);else e.value=v;}"
        + "else if(e.isContentEditable){try{document.execCommand('selectAll',false,null);document.execCommand('insertText',false,v);}catch(x){}"
        + "if((e.innerText||'').trim()!==v.trim())e.textContent=v;}else return 'NOT_EDITABLE';"
        + "['beforeinput','input','change','keyup'].forEach(function(t){try{e.dispatchEvent(new InputEvent(t,{bubbles:true,inputType:'insertText',data:v}));}catch(x){e.dispatchEvent(new Event(t,{bubbles:true}));}});"
        + "if(s){if(e.form){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}"
        + "else{e.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));"
        + "e.dispatchEvent(new KeyboardEvent('keyup',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));}}"
        + "return 'OK';})(%d,%s,%s)";
    String out = text(eval(String.format(js, index, JSONObject.quote(value), submit ? "true" : "false")));
    if (out.startsWith("NO_ELEMENT")) return "编号 " + index + " 不存在，先 observe";
    if (out.startsWith("STALE")) return "编号 " + index + " 已失效，重新 observe";
    if (out.startsWith("NOT_EDITABLE")) return "编号 " + index + " 不是文本输入区，重新 observe 并选择正文编辑器";
    Thread.sleep(submit ? 1200 : 350);
    if (submit) waitSettle(6000);
    return "已写入 " + value.length() + " 字" + (submit ? "并提交" : "");
  }

  private String insertHtml(int index, String html) throws Exception {
    String js = "(function(i,h){var A=window.__auv;if(!A||!A.els||!A.els[i])return 'NO_ELEMENT';"
        + "var e=A.els[i];if(!e.isConnected)return 'STALE';"
        + "try{e.scrollIntoView({block:'center'});}catch(x){}"
        + "try{e.focus();}catch(x){}"
        + "var plain=h.replace(/<[^>]+>/g,' ').replace(/\\s+/g,' ').trim();"
        + "try{var dt=new DataTransfer();dt.setData('text/html',h);dt.setData('text/plain',plain);"
        + "var ev=new ClipboardEvent('paste',{clipboardData:dt,bubbles:true,cancelable:true});e.dispatchEvent(ev);"
        + "if(e.innerHTML&&e.innerHTML.length>plain.length*0.5)return 'PASTE_OK';}catch(x){}"
        + "try{document.execCommand('insertHTML',false,h);}catch(x){}"
        + "if(e.innerHTML&&e.innerHTML.length>10)return 'EXEC_OK';"
        + "if(e.isContentEditable){e.innerHTML=h;return 'INNER_OK';}"
        + "return 'FAILED';})(%d,%s)";
    String before = elementLength(index);
    String out = text(eval(String.format(js, index, JSONObject.quote(html))));
    if (out.startsWith("NO_ELEMENT")) return "编号 " + index + " 不存在，先 observe 重新取编号";
    if (out.startsWith("STALE")) return "编号 " + index + " 已失效，重新 observe 重新取编号";
    if (out.startsWith("FAILED")) return "写入失败：编号 " + index + " 不是正文编辑区，用 observe 里标 ★可编辑 的编号";
    Thread.sleep(600);
    String after = elementLength(index);
    if (after != null && !after.equals(before)) return "正文已写入，当前编辑器里有 " + after + " 字";
    return "编辑区字数没变化（写入方式 " + out + "），可能被页面挡住了；用 observe 看 ★可编辑 那一行确认编号";
  }

  /** 返回指定编号元素当前的正文字数，取不到返回 null。 */
  private String elementLength(int index) {
    String js = "(function(i){var A=window.__auv;if(!A||!A.els||!A.els[i])return '';var e=A.els[i];"
        + "var v=(e.isContentEditable||e.tagName==='TEXTAREA')?(e.innerText||e.value||''):(typeof e.value==='string'?e.value:'');"
        + "return String((v||'').replace(/\\s+/g,'').length);})(%d)";
    try {
      String raw = text(eval(String.format(js, index)));
      if (raw == null) return null;
      raw = raw.replace("\"", "").trim();
      return raw.isEmpty() ? null : raw;
    } catch (Exception e) {
      return null;
    }
  }

  private String pressKey(String key) throws Exception {
    String js = "(function(k){var e=document.activeElement||document.body;"
        + "var codes={Enter:13,Escape:27,Tab:9,ArrowDown:40,ArrowUp:38,Space:32};"
        + "var c=codes[k]||0;"
        + "['keydown','keypress','keyup'].forEach(function(t){e.dispatchEvent(new KeyboardEvent(t,{key:k,code:k,keyCode:c,which:c,bubbles:true,cancelable:true}));});"
        + "if(k==='Enter'&&e.form){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}"
        + "return 'OK';})(%s)";
    text(eval(String.format(js, JSONObject.quote(key))));
    Thread.sleep(600);
    return "已发送按键 " + key;
  }

  private String click(String selector) throws Exception {
    String js = "(function(s){var e=document.querySelector(s);if(!e)return 'NOT_FOUND';"
        + "try{e.scrollIntoView({block:'center'});}catch(x){}"
        + "try{e.focus();}catch(x){}"
        + "var r=e.getBoundingClientRect();var cx=r.left+r.width/2,cy=r.top+r.height/2;"
        + "['pointerdown','mousedown','pointerup','mouseup','click'].forEach(function(t){"
        + "try{e.dispatchEvent(new MouseEvent(t,{bubbles:true,cancelable:true,clientX:cx,clientY:cy,view:window}));}catch(x){}});"
        + "try{if(typeof e.click==='function')e.click();}catch(x){}"
        + "return 'OK';})(%s)";
    String out = text(eval(String.format(js, JSONObject.quote(selector))));
    if (out.startsWith("NOT_FOUND")) return "选择器没命中：" + selector + "，改用 observe 的编号";
    Thread.sleep(700);
    waitSettle(2500);
    return "已点击 " + selector;
  }

  private String clickText(String needle) throws Exception {
    String js = "(function(t){var t2=t.toLowerCase();"
        + "var list=[].slice.call(document.querySelectorAll('a,button,[role=button],[onclick],input[type=submit],input[type=button],span,div'));"
        + "var hit=list.find(function(e){return ((e.innerText||e.value||'')+'').trim()===t;});"
        + "if(!hit)hit=list.find(function(e){return ((e.innerText||e.value||'')+'').trim().toLowerCase().indexOf(t2)>=0&&e.children.length<3;});"
        + "if(!hit)return 'NOT_FOUND';"
        + "try{hit.scrollIntoView({block:'center'});}catch(x){}"
        + "try{hit.click();}catch(x){}"
        + "return 'OK';})(%s)";
    String out = text(eval(String.format(js, JSONObject.quote(needle))));
    if (out.startsWith("NOT_FOUND")) return "没找到文字为“" + needle + "”的元素，先 observe 看看";
    Thread.sleep(700);
    return "已点击“" + needle + "”";
  }

  private String scroll(String direction, int times) throws Exception {
    int n = Math.max(1, Math.min(10, times));
    String js;
    if ("top".equalsIgnoreCase(direction)) js = "window.scrollTo({top:0,behavior:'smooth'});'OK'";
    else if ("bottom".equalsIgnoreCase(direction)) js = "window.scrollTo({top:document.body.scrollHeight,behavior:'smooth'});'OK'";
    else {
      String sign = "up".equalsIgnoreCase(direction) ? "-" : "";
      js = "window.scrollBy({top:" + sign + "Math.round(innerHeight*0.85*" + n + "),behavior:'smooth'});'OK'";
    }
    text(eval(js));
    Thread.sleep(600);
    return "已滚动到 " + direction;
  }

  // ---------- 基础原语 ----------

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

  /** 等 DOM 稳定：连续两次快照长度一致即认为稳了。 */
  private void waitSettle(long budgetMs) {
    long end = System.currentTimeMillis() + budgetMs;
    int last = -1;
    int stable = 0;
    while (System.currentTimeMillis() < end) {
      int now;
      try {
        now = text(eval("document.body?document.body.innerText.length:0")).hashCode();
      } catch (Exception e) {
        return;
      }
      if (now == last) {
        stable++;
        if (stable >= 2) return;
      } else {
        stable = 0;
        last = now;
      }
      try { Thread.sleep(280); } catch (InterruptedException e) { return; }
    }
  }

  private String navigate(String url) throws Exception {
    if (!(url.startsWith("http://") || url.startsWith("https://"))) return "只接受 http/https 网址";
    app.runOnUiThread(() -> app.web.loadUrl(url));
    boolean ok = waitLoad(25000);
    String title = text(eval("document.title"));
    return (ok ? "已打开 " : "加载较慢，先继续：") + url + "\n标题：" + title;
  }

  private boolean waitLoad(long millis) throws Exception {
    Thread.sleep(400);
    long end = System.currentTimeMillis() + millis;
    while (System.currentTimeMillis() < end) {
      if ("complete".equals(text(eval("document.readyState")))) {
        waitSettle(1200);
        return true;
      }
      Thread.sleep(350);
    }
    return false;
  }

  private String readPage(int max) throws Exception {
    String js = "(function(m){var n=document.querySelector('article,main,[role=main]')||document.body;"
        + "var t=(n.innerText||'').replace(/\\n{3,}/g,'\\n\\n').trim();return t.slice(0,m);})(%d)";
    String out = text(eval(String.format(js, Math.max(200, max))));
    return out.isEmpty() ? "页面没有可读正文" : out;
  }

  private String pageAction(String action) throws Exception {
    if ("back".equalsIgnoreCase(action)) {
      app.runOnUiThread(() -> { if (app.web.canGoBack()) app.web.goBack(); });
      waitLoad(15000);
      return "已后退";
    }
    if ("forward".equalsIgnoreCase(action)) {
      app.runOnUiThread(() -> { if (app.web.canGoForward()) app.web.goForward(); });
      waitLoad(15000);
      return "已前进";
    }
    app.runOnUiThread(() -> app.web.reload());
    waitLoad(18000);
    return "已刷新";
  }

  private String waitSeconds(double seconds) throws Exception {
    long ms = (long) (Math.max(0.2, Math.min(30, seconds)) * 1000);
    Thread.sleep(ms);
    return "已等待 " + (ms / 1000.0) + " 秒";
  }

  private String todoWrite(JSONObject a) throws Exception {
    JSONArray items = a.optJSONArray("items");
    JSONArray done = a.optJSONArray("done");
    while (todos.length() > 0) todos.remove(0);
    StringBuilder sb = new StringBuilder("任务清单：\n");
    for (int i = 0; items != null && i < items.length(); i++) {
      boolean finished = false;
      for (int d = 0; done != null && d < done.length(); d++) if (done.optInt(d, -1) == i) finished = true;
      JSONObject todo = new JSONObject().put("text", items.optString(i, "")).put("done", finished);
      todos.put(todo);
      sb.append(finished ? "☑ " : "☐ ").append(items.optString(i, "")).append('\n');
    }
    sink.line("todo", sb.toString().trim());
    int total = items == null ? 0 : items.length();
    int finishedCount = 0;
    for (int i = 0; i < todos.length(); i++) if (todos.optJSONObject(i).optBoolean("done", false)) finishedCount++;
    return "清单已更新：共 " + total + " 项，已完成 " + finishedCount + " 项。"
        + (finishedCount >= total ? "全部完成，直接给用户最终结论。" : "继续做下一项，不要复述清单。");
  }

  // ---------- 截图 ----------

  private String screenshot() throws Exception {
    Bitmap shot = capture();
    if (shot == null) return "截图失败";
    File file = new File(shotsDir(), "shot-" + System.currentTimeMillis() + ".png");
    try (OutputStream out = new FileOutputStream(file)) {
      shot.compress(Bitmap.CompressFormat.PNG, 92, out);
    }
    shot.recycle();
    sink.image(file.getAbsolutePath());
    return "已截图并显示：" + file.getAbsolutePath();
  }

  private Bitmap capture() throws Exception {
    final CountDownLatch latch = new CountDownLatch(1);
    final Bitmap[] out = new Bitmap[1];
    app.runOnUiThread(() -> {
      try {
        WebView view = app.web;
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0) { latch.countDown(); return; }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
          int[] loc = new int[2];
          view.getLocationInWindow(loc);
          Rect rect = new Rect(loc[0], loc[1], loc[0] + w, loc[1] + h);
          PixelCopy.request(app.getWindow(), rect, bitmap, result -> {
            out[0] = result == PixelCopy.SUCCESS ? bitmap : fallbackDraw(view);
            latch.countDown();
          }, new Handler(Looper.getMainLooper()));
        } else {
          out[0] = fallbackDraw(view);
          latch.countDown();
        }
      } catch (Exception e) {
        latch.countDown();
      }
    });
    latch.await(15, TimeUnit.SECONDS);
    return out[0];
  }

  private static Bitmap fallbackDraw(WebView view) {
    try {
      Bitmap bitmap = Bitmap.createBitmap(Math.max(1, view.getWidth()), Math.max(1, view.getHeight()), Bitmap.Config.ARGB_8888);
      view.draw(new Canvas(bitmap));
      return bitmap;
    } catch (Exception e) {
      return null;
    }
  }

  private String snapshotDataUrl() throws Exception {
    Bitmap shot = capture();
    if (shot == null) return null;
    int width = shot.getWidth();
    int height = shot.getHeight();
    int target = 760;
    if (width > target) {
      int h = Math.max(1, Math.round(height * target / (float) width));
      Bitmap scaled = Bitmap.createScaledBitmap(shot, target, h, true);
      shot.recycle();
      shot = scaled;
    }
    java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
    shot.compress(Bitmap.CompressFormat.JPEG, 62, buffer);
    shot.recycle();
    String b64 = android.util.Base64.encodeToString(buffer.toByteArray(), android.util.Base64.NO_WRAP);
    return "data:image/jpeg;base64," + b64;
  }

  /** 用户没填时，从服务商模型列表里按名字关键字挑一个。 */
  private String autoPick(String prefKey) {
    try {
      String base = app.prefs.getString("ai.url", "");
      if (base.isEmpty()) return "";
      String token = "";
      try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}
      boolean video = "ai.video.model".equals(prefKey);
      JSONArray ids = ServiceClient.models(base, token);
      // 优先按更具体的名字挑，剩下的交给共用的种类判断
      String[] keys = video
          ? new String[]{"grok-imagine-video", "sora", "veo", "kling", "seedance", "hailuo", "cogvideo", "hunyuan-video", "wan", "pika", "luma", "video"}
          : new String[]{"grok-imagine-image", "gpt-image", "dall-e", "flux", "seedream", "imagen", "stable-diffusion", "kolors", "ideogram", "recraft", "qwen-image", "nano-banana", "cogview", "image"};
      for (String key : keys) {
        for (int i = 0; i < ids.length(); i++) {
          String name = ids.optString(i, "");
          String low = name.toLowerCase();
          // 视频模型名里常带 image（grok-imagine-video），按种类互斥排除
          if (video ? low.contains("image") && !low.contains("video") : low.contains("video")) continue;
          if (low.contains(key)) {
            app.prefs.edit().putString(prefKey, name).apply();
            sink.line("info", "自动选中" + (video ? "视频" : "图像") + "模型：" + name);
            return name;
          }
        }
      }
      // 精确关键字没命中，退回共用判断，避免漏掉 nano-banana / t2i 这类名字
      for (int i = 0; i < ids.length(); i++) {
        String name = ids.optString(i, "");
        if (!MainActivity.matchesKind(name, video ? "video" : "image")) continue;
        app.prefs.edit().putString(prefKey, name).apply();
        sink.line("info", "自动选中" + (video ? "视频" : "图像") + "模型：" + name);
        return name;
      }
    } catch (Exception ignored) {}
    return "";
  }

  /** 把服务商真实支持的图像模型列出来，失败时直接告诉用户该填哪个。 */
  private String imageCandidates() {
    try {
      String base = app.prefs.getString("ai.url", "");
      if (base.isEmpty()) return "";
      String token = "";
      try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}
      JSONArray ids = ServiceClient.models(base, token);
      StringBuilder out = new StringBuilder();
      int count = 0;
      for (int i = 0; i < ids.length() && count < 10; i++) {
        String name = ids.optString(i, "");
        if (!MainActivity.matchesKind(name, "image")) continue;
        if (out.length() > 0) out.append("、");
        out.append(name);
        count++;
      }
      return out.toString();
    } catch (Exception e) {
      return "";
    }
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
    // 视频模型被填进图像位（grok-imagine-video 之类）会让接口直接 400，这里自动换掉
    if (!model.isEmpty() && model.toLowerCase().contains("video")) {
      sink.line("warn", "图像模型位填的是视频模型 " + model + "，自动换一个图像模型");
      String fixed = autoPick("ai.image.model");
      if (!fixed.isEmpty()) model = fixed;
    }
    if (model.isEmpty()) model = autoPick("ai.image.model");
    if (model.isEmpty()) throw new Exception("还没设置图像模型：设置 → AI 服务 → 图像 → 选一个");
    String token = "";
    try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}
    sink.line("info", "生成图片中：" + clip(prompt, 60));

    // 按顺序试多种写法，每次都把服务端真实报错记下来，最后原样告诉用户
    java.util.List<String> errors = new java.util.ArrayList<>();
    JSONObject data = null;
    for (MediaClient.ImageShape shape : MediaClient.imageShapes()) {
      try {
        data = MediaClient.imageOnce(base, token, model, prompt, size, shape);
        break;
      } catch (Exception e) {
        String m = e.getMessage() == null ? "未知原因" : e.getMessage();
        errors.add(shape.label + " → " + clip(m, 160));
      }
    }
    if (data == null) {
      StringBuilder sb = new StringBuilder("生图失败（模型 " + model + "）：");
      for (int i = 0; i < errors.size() && i < 6; i++) {
        sb.append("\n· ").append(errors.get(i));
      }
      String hint = imageCandidates();
      if (!hint.isEmpty()) sb.append("\n可用图像模型：").append(hint);
      throw new Exception(sb.toString());
    }

    File file = new File(shotsDir(), "gen-" + System.currentTimeMillis() + ".png");
    String url = data.optString("url", "");
    if (!url.isEmpty()) {
      MediaClient.download(url, token, file);
    } else {
      String b64 = data.optString("b64_json", "");
      if (b64.isEmpty()) return "生图返回里既没有 url 也没有 base64，检查图像模型是否支持";
      byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
      try (OutputStream out = new FileOutputStream(file)) { out.write(bytes); }
    }
    String imageName = "auv-" + stamp() + ".png";
    String imageUri = Gallery.publish(app, file, imageName, false);
    if (imageUri != null) {
      sink.image(imageUri);
      return "图片已生成，存到相册 " + Gallery.IMAGE_FOLDER + "/" + imageName;
    }
    sink.image(file.getAbsolutePath());
    return "图片已生成（应用私有目录，相册没写进去）：" + file.getAbsolutePath();
  }

  private String videoGenerate(String prompt, String size, String seconds) throws Exception {
    String base = app.prefs.getString("ai.url", "");
    String model = app.prefs.getString("ai.video.model", "");
    String low = model.toLowerCase();
    boolean looksVideo = low.contains("video") || low.contains("sora") || low.contains("veo")
        || low.contains("kling") || low.contains("seedance") || low.contains("hailuo");
    if (!model.isEmpty() && !looksVideo) {
      sink.line("warn", "视频模型位填的是 " + model + "，不像视频模型，自动换一个");
      String fixed = autoPick("ai.video.model");
      if (!fixed.isEmpty()) model = fixed;
    }
    if (model.isEmpty()) model = autoPick("ai.video.model");
    if (model.isEmpty()) throw new Exception("还没设置视频模型：设置 → AI 服务 → 视频 → 选一个");
    String token = "";
    try { token = SecretStore.get(app.prefs, "ai.token"); } catch (Exception ignored) {}
    sink.line("info", "提交视频任务：" + clip(prompt, 60));
    JSONObject created;
    try {
      created = MediaClient.videoCreate(base, token, model, prompt, size, seconds, app.prefs.getString("ai.video.path", ""));
    } catch (Exception e) {
      String m = e.getMessage();
      throw new Exception("视频任务提交失败：" + (m == null ? "未知原因" : m));
    }
    String taskId = created.optString("task_id", "");
    String early = created.optString("url", "");
    if (!early.isEmpty()) {
      File ready = new File(shotsDir(), "vid-" + System.currentTimeMillis() + ".mp4");
      MediaClient.download(early, token, ready);
      return publishVideo(ready);
    }
    if (taskId.isEmpty()) throw new Exception("视频接口没返回任务号，也没给成品地址");
    sink.step("视频生成中 · 任务 " + taskId);
    long deadline = System.currentTimeMillis() + 8 * 60 * 1000L;
    int tick = 0;
    while (System.currentTimeMillis() < deadline) {
      if (stopped) return "已停止等待视频任务 " + taskId;
      Thread.sleep(6000);
      JSONObject state;
      try {
        state = MediaClient.videoQuery(base, token, taskId, "");
      } catch (Exception e) {
        if (++tick > 3) throw e;
        continue;
      }
      String status = state.optString("status", "running");
      if ("done".equals(status)) {
        String url = state.optString("url", "");
        File file = new File(shotsDir(), "vid-" + System.currentTimeMillis() + ".mp4");
        if (!url.isEmpty() && url.startsWith("http")) {
          MediaClient.download(url, token, file);
        } else if (!url.isEmpty()) {
          byte[] bytes = android.util.Base64.decode(url, android.util.Base64.DEFAULT);
          try (OutputStream out = new FileOutputStream(file)) { out.write(bytes); }
        } else {
          byte[] bytes = MediaClient.fetchContent(base, token, taskId, state.optString("_route", ""));
          try (OutputStream out = new FileOutputStream(file)) { out.write(bytes); }
        }
        return publishVideo(file);
      }
      if ("failed".equals(status)) return "视频任务失败：" + state.optString("raw_status", "未知状态");
      tick++;
      sink.step("视频生成中 · 已等 " + (tick * 6) + " 秒");
    }
    return "视频任务超时（8 分钟），任务号 " + taskId + "，稍后可在服务商后台查结果";
  }

  /** 落进相册 Movies/auv，面板里给可点的播放按钮。 */
  private String publishVideo(File file) {
    String name = "auv-" + stamp() + ".mp4";
    String uri = Gallery.publish(app, file, name, true);
    if (uri != null) {
      sink.video(uri);
      return "视频已生成，存到相册 " + Gallery.VIDEO_FOLDER + "/" + name + "（相册、文件管理器都能直接看到，点卡片即可播放）";
    }
    sink.video(file.getAbsolutePath());
    return "视频已生成（应用私有目录）：" + file.getAbsolutePath();
  }

  private static String stamp() {
    return new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date());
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
