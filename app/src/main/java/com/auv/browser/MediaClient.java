package com.auv.browser;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 生图 / 生视频的通用层：不绑定任何一家中转。
 *
 * 做法是「协议试探」：把主流写法按顺序各发一次，谁能通就用谁，并且记住成功的那条路径，
 * 下次直接命中。所以同一个 APK 换到别的中转、别的模型名，也不需要改代码。
 */
final class MediaClient {

  /** 进程内记住上次成功的协议，下次优先。 */
  private static volatile String imageRoute = "";
  private static volatile String videoRoute = "";
  private static volatile String pollRoute = "";

  static String routeInfo() {
    return (imageRoute.isEmpty() ? "" : "生图走 " + imageRoute)
        + (videoRoute.isEmpty() ? "" : (imageRoute.isEmpty() ? "" : " · ") + "视频走 " + videoRoute);
  }

  private static final class Attempt {
    final String path;
    final JSONObject body;
    final boolean chat;

    Attempt(String path, JSONObject body, boolean chat) {
      this.path = path;
      this.body = body;
      this.chat = chat;
    }
  }

  // ======================= 生图 =======================

  /** 一种生图写法：路径 + 请求体 + 是否走对话接口 + 给人看的名字。 */
  static final class ImageShape {
    final String path;
    final JSONObject body;
    final boolean chat;
    final String label;

    ImageShape(String path, JSONObject body, boolean chat, String label) {
      this.path = path;
      this.body = body;
      this.chat = chat;
      this.label = label;
    }
  }

  /**
   * 主流生图写法，按「最可能通用」排序。不绑定任何一家中转：
   * OpenAI 标准 /images/generations 排最前，后面依次是各家兼容层与对话式生图。
   * 用户手填的路径或上次成功的路径会被提到最前。
   */
  static List<ImageShape> imageShapes() {
    List<ImageShape> out = new ArrayList<ImageShape>();
    try {
      out.add(new ImageShape("/images/generations", obj().put("model", "").put("prompt", "")
          .put("n", 1).put("size", ""), false, "OpenAI /images/generations"));
      out.add(new ImageShape("/images/generations", obj().put("model", "").put("prompt", "")
          .put("n", 1).put("size", "").put("response_format", "b64_json"), false,
          "/images/generations + b64_json"));
      out.add(new ImageShape("/images/generations", obj().put("model", "").put("prompt", ""),
          false, "/images/generations 极简"));
      out.add(new ImageShape("/images/generations", obj().put("model", "").put("prompt", "")
          .put("response_format", "url"), false, "/images/generations + url"));
      out.add(new ImageShape("/images/generations", obj().put("model", "").put("prompt", "")
          .put("n", 1).put("size", "").put("aspect_ratio", "1:1"), false,
          "/images/generations + aspect_ratio"));
      out.add(new ImageShape("/images/generations", obj().put("model", "").put("prompt", "")
          .put("n", 1).put("size", "").put("generation_config", obj().put("number_of_images", 1)
              .put("image_size", "")), false, "/images/generations + generation_config"));
      out.add(new ImageShape("/image/generations", obj().put("model", "").put("prompt", "")
          .put("n", 1).put("size", ""), false, "/image/generations"));
      out.add(new ImageShape("/images/generate", obj().put("model", "").put("prompt", ""),
          false, "/images/generate"));
      out.add(new ImageShape("/chat/completions", obj(), true, "对话式生图 /chat/completions"));
    } catch (Exception ignored) {
    }
    return out;
  }

  /** 用给定写法发一次请求，成功返回 {url 或 b64_json}，失败抛异常（带服务端真实报错）。 */
  static JSONObject imageOnce(String base, String token, String model, String prompt,
                              String size, ImageShape shape) throws Exception {
    String root = base.replaceAll("/+$", "");
    String dim = size == null || size.isEmpty() ? "1024x1024" : size;
    JSONObject body = fillShape(shape, model, prompt, dim);
    JSONObject reply = postWithV1(root, shape.path, token, body, 240000);
    JSONObject media = shape.chat ? fromChat(reply) : normalize(reply);
    media.put("_route", shape.path);
    imageRoute = shape.path;
    return media;
  }

  /** 有的中转 base 不带 /v1、路径却要带 /v1；两种都试，谁通报错就用谁。 */
  private static JSONObject postWithV1(String root, String path, String token, JSONObject body, int timeout) throws Exception {
    List<String> paths = new ArrayList<String>();
    paths.add(path);
    if (!root.matches(".*/v1$") && !path.startsWith("/v1/")) paths.add("/v1" + path);
    Exception last = null;
    for (String p : paths) {
      try {
        return ServiceClient.rawPost(root + p, token, body, timeout);
      } catch (Exception e) {
        last = e;
      }
    }
    throw last == null ? new IOException("请求失败") : last;
  }

  /** 把占位模板填成真实请求体。 */
  private static JSONObject fillShape(ImageShape shape, String model, String prompt, String dim) throws Exception {
    if (shape.chat) return chatImageBody(model, prompt);
    JSONObject body = new JSONObject(shape.body.toString());
    body.put("model", model);
    body.put("prompt", prompt);
    if (body.has("size")) body.put("size", dim);
    if (body.has("input")) body.put("input", prompt);
    JSONObject gen = body.optJSONObject("generation_config");
    if (gen != null && gen.has("image_size")) gen.put("image_size", dim);
    return body;
  }

  private static JSONObject chatImageBody(String model, String prompt) throws Exception {
    try {
      JSONObject message = obj().put("role", "user").put("content", prompt);
      JSONArray messages = new JSONArray().put(message);
      JSONArray modalities = new JSONArray().put("image").put("text");
      return obj().put("model", model).put("messages", messages).put("modalities", modalities)
          .put("image_config", obj().put("aspect_ratio", "1:1"));
    } catch (Exception e) {
      return new JSONObject();
    }
  }

  /** 从对话回包里取图（gpt-image-1 / gemini 图片模式）。 */
  private static JSONObject fromChat(JSONObject reply) throws Exception {
    JSONObject choice = reply.optJSONArray("choices") == null ? null : reply.optJSONArray("choices").optJSONObject(0);
    JSONObject message = choice == null ? null : choice.optJSONObject("message");
    if (message != null) {
      JSONArray images = message.optJSONArray("images");
      for (int i = 0; images != null && i < images.length(); i++) {
        JSONObject image = images.optJSONObject(i);
        if (image == null) continue;
        JSONObject ref = image.optJSONObject("image_url");
        String url = ref != null ? ref.optString("url", "") : image.optString("url", "");
        if (!url.isEmpty()) return wrap(url);
      }
      Object content = message.opt("content");
      if (content instanceof JSONArray) {
        JSONArray parts = (JSONArray) content;
        for (int i = 0; i < parts.length(); i++) {
          JSONObject part = parts.optJSONObject(i);
          if (part == null) continue;
          JSONObject ref = part.optJSONObject("image_url");
          String url = ref != null ? ref.optString("url", "") : part.optString("url", "");
          if (!url.isEmpty()) return wrap(url);
        }
      }
    }
    return normalize(reply);
  }

  // ======================= 视频 =======================

  /** 提交视频任务。返回 {task_id, url, status, _route}，url 非空表示同步就出片了。 */
  static JSONObject videoCreate(String base, String token, String model, String prompt,
                                String size, String seconds, String override) throws Exception {
    String root = base.replaceAll("/+$", "");
    String dim = size == null || size.isEmpty() ? "1280x720" : size;
    String length = seconds == null || seconds.trim().isEmpty() ? "5" : seconds.trim();

    List<Attempt> attempts = videoAttempts(model, prompt, dim, length, root);
    if (override != null && !override.trim().isEmpty()) reorder(attempts, override.trim());
    else if (!videoRoute.isEmpty()) reorder(attempts, videoRoute);

    List<String> errors = new ArrayList<String>();
    for (Attempt attempt : attempts) {
      try {
        JSONObject reply = postWithV1(root, attempt.path, token, attempt.body, 180000);
        String id = firstString(reply, "id", "task_id", "taskId", "taskID", "request_id", "requestId", "job_id", "jobId", "video_id");
        JSONObject data = reply.optJSONObject("data");
        if (id.isEmpty() && data != null) id = firstString(data, "id", "task_id", "taskId", "request_id", "job_id", "video_id");
        JSONObject result = reply.optJSONObject("result");
        if (id.isEmpty() && result != null) id = firstString(result, "id", "task_id", "taskId", "request_id", "job_id");

        String url = "";
        try { url = normalize(reply).optString("url", ""); } catch (Exception ignored) { }
        if (url.isEmpty() && data != null) { try { url = normalize(data).optString("url", ""); } catch (Exception ignored) { } }

        if (id.isEmpty() && url.isEmpty()) {
          errors.add(attempt.path + " → 没有任务号：" + clip(reply.toString(), 90));
          continue;
        }
        videoRoute = attempt.path;
        JSONObject out = new JSONObject().put("_route", attempt.path).put("task_id", id);
        if (!url.isEmpty()) out.put("status", "done").put("url", url);
        return out;
      } catch (Exception e) {
        errors.add(attempt.path + " → " + brief(e));
      }
    }
    throw new IOException("试过 " + attempts.size() + " 种视频写法都不通：" + join(errors, 4));
  }

  private static List<Attempt> videoAttempts(String model, String prompt, String dim, String length, String root) throws Exception {
    List<Attempt> out = new ArrayList<Attempt>();
    out.add(new Attempt("/videos", obj().put("model", model).put("prompt", prompt)
        .put("seconds", length).put("size", dim), false));
    out.add(new Attempt("/videos", obj().put("model", model).put("prompt", prompt)
        .put("aspect_ratio", "16:9").put("video_length", length).put("resolution_name", "720p"), false));
    out.add(new Attempt("/videos", obj().put("model", model).put("prompt", prompt)
        .put("duration", Integer.parseInt(digits(length, 5))), false));
    out.add(new Attempt("/video/generations", obj().put("model", model).put("prompt", prompt)
        .put("size", dim).put("seconds", length), false));
    out.add(new Attempt("/videos/generations", obj().put("model", model).put("prompt", prompt)
        .put("size", dim).put("seconds", length), false));
    out.add(new Attempt("/video/create", obj().put("model", model).put("prompt", prompt)
        .put("duration", Integer.parseInt(digits(length, 5))), false));
    if (!root.matches(".*/v1$")) {
      out.add(new Attempt("/v1/videos", obj().put("model", model).put("prompt", prompt)
          .put("seconds", length).put("size", dim), false));
    }
    return out;
  }

  /** 查任务状态。返回 {status(done/failed/running), url, raw_status}。 */
  static JSONObject videoQuery(String base, String token, String taskId, String override) throws Exception {
    String root = base.replaceAll("/+$", "");
    List<String> paths = new ArrayList<String>();
    if (override != null && !override.trim().isEmpty()) paths.add(override.trim());
    else if (!pollRoute.isEmpty()) paths.add(pollRoute);
    String[] defaults = {"/videos/", "/video/generations/", "/videos/generations/", "/tasks/",
        "/video/", "/jobs/", "/v1/videos/"};
    for (String suffix : defaults) {
      String path = suffix + taskId;
      if (!paths.contains(path)) paths.add(path);
    }

    List<String> errors = new ArrayList<String>();
    for (String path : paths) {
      try {
        JSONObject reply = ServiceClient.rawGet(root + path, token, 60000);
        JSONObject out = readVideoState(reply);
        if ("running".equals(out.optString("status")) && out.optString("url").isEmpty()
            && out.optString("raw_status").isEmpty()) {
          errors.add(path + " → 回包认不出状态");
          continue;
        }
        pollRoute = path;
        out.put("_route", path);
        return out;
      } catch (Exception e) {
        errors.add(path + " → " + brief(e));
      }
    }
    throw new IOException("查任务状态失败：" + join(errors, 3));
  }

  private static JSONObject readVideoState(JSONObject reply) throws Exception {
    JSONObject src = reply;
    JSONObject data = reply.optJSONObject("data");
    if (data != null) src = data;
    JSONObject result = src.optJSONObject("result");
    if (result != null) src = result;

    String raw = firstString(src, "status", "state", "task_status", "taskStatus", "phase");
    if (raw.isEmpty()) raw = firstString(reply, "status", "state");

    String url = "";
    try { url = normalize(src).optString("url", ""); } catch (Exception ignored) { }
    if (url.isEmpty()) url = firstString(src, "video_url", "videoUrl", "output_url", "outputUrl", "download_url", "file_url");
    if (url.isEmpty()) {
      JSONArray videos = src.optJSONArray("videos");
      if (videos != null && videos.length() > 0) {
        JSONObject first = videos.optJSONObject(0);
        if (first != null) url = firstString(first, "url", "video_url", "src");
      }
    }
    String status = normalizeStatus(raw);
    if (url.isEmpty() && raw.isEmpty()) status = "running";
    if (!url.isEmpty() && "running".equals(status)) status = "done";
    return new JSONObject().put("status", status).put("url", url).put("raw_status", raw);
  }

  private static String normalizeStatus(String value) {
    String v = value == null ? "" : value.toLowerCase();
    if (v.contains("succeed") || v.contains("success") || v.contains("done") || v.contains("complete")
        || v.contains("finish") || v.equals("ok")) return "done";
    if (v.contains("fail") || v.contains("error") || v.contains("cancel") || v.contains("reject")) return "failed";
    return "running";
  }

  /** 成片地址拿不到时，试 /content 之类的二进制端点。 */
  static void download(String url, String token, File file) throws Exception {
    if (url == null || url.isEmpty()) throw new IOException("没有可下载的地址");
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    connection.setConnectTimeout(15000);
    connection.setReadTimeout(180000);
    connection.setInstanceFollowRedirects(true);
    if (token != null && !token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
    try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(file)) {
      byte[] buffer = new byte[32768];
      int read;
      while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
    } finally {
      connection.disconnect();
    }
    if (file.length() == 0) throw new IOException("下载到 0 字节");
  }

  /** 任务完成了但没给地址：挨个试 content 端点。 */
  static byte[] fetchContent(String base, String token, String taskId, String pollPath) throws Exception {
    String root = base.replaceAll("/+$", "");
    List<String> paths = new ArrayList<String>();
    if (pollPath != null && !pollPath.isEmpty()) paths.add(pollPath.replaceAll("/+$", "") + "/content");
    String[] defaults = {"/videos/" + taskId + "/content", "/video/generations/" + taskId + "/content",
        "/videos/" + taskId + "/file", "/videos/" + taskId + "/download"};
    for (String path : defaults) if (!paths.contains(path)) paths.add(path);

    List<String> errors = new ArrayList<String>();
    for (String path : paths) {
      HttpURLConnection connection = null;
      try {
        connection = (HttpURLConnection) URI.create(root + path).toURL().openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(180000);
        if (token != null && !token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
        int code = connection.getResponseCode();
        if (code < 200 || code >= 300) { errors.add(path + " → HTTP " + code); continue; }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream in = connection.getInputStream()) {
          byte[] chunk = new byte[32768];
          int read;
          while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
        }
        if (buffer.size() > 0) return buffer.toByteArray();
        errors.add(path + " → 空内容");
      } catch (Exception e) {
        errors.add(path + " → " + brief(e));
      } finally {
        if (connection != null) connection.disconnect();
      }
    }
    throw new IOException("拿不到成片文件：" + join(errors, 3));
  }

  // ======================= 回包归一 =======================

  /** 从任意常见形状里抠出 url 或 base64。 */
  static JSONObject normalize(JSONObject response) throws Exception {
    List<JSONObject> pools = new ArrayList<JSONObject>();
    JSONArray data = response.optJSONArray("data");
    if (data != null) for (int i = 0; i < data.length() && i < 3; i++) {
      JSONObject item = data.optJSONObject(i);
      if (item != null) pools.add(item);
    }
    JSONArray images = response.optJSONArray("images");
    if (images != null) for (int i = 0; i < images.length() && i < 3; i++) {
      JSONObject item = images.optJSONObject(i);
      if (item != null) pools.add(item);
    }
    JSONArray output = response.optJSONArray("output");
    if (output != null) for (int i = 0; i < output.length() && i < 3; i++) {
      JSONObject item = output.optJSONObject(i);
      if (item != null) pools.add(item);
    }
    JSONArray videos = response.optJSONArray("videos");
    if (videos != null) for (int i = 0; i < videos.length() && i < 3; i++) {
      JSONObject item = videos.optJSONObject(i);
      if (item != null) pools.add(item);
    }
    pools.add(response);
    JSONObject dataObject = response.optJSONObject("data");
    if (dataObject != null) pools.add(dataObject);
    JSONObject resultObject = response.optJSONObject("result");
    if (resultObject != null) pools.add(resultObject);

    String[] keys = {"url", "video_url", "videoUrl", "output_url", "b64_json", "b64", "base64",
        "image", "image_base64", "image_url", "file_url", "download_url"};
    for (JSONObject pool : pools) {
      if (pool == null) continue;
      for (String key : keys) {
        String value = pool.optString(key, "");
        if (value.isEmpty() || "null".equals(value)) continue;
        return wrap(value);
      }
      JSONObject ref = pool.optJSONObject("image_url");
      if (ref != null) {
        String value = ref.optString("url", "");
        if (!value.isEmpty()) return wrap(value);
      }
      JSONArray urls = pool.optJSONArray("image_urls");
      if (urls != null && urls.length() > 0) {
        String value = urls.optString(0, "");
        if (!value.isEmpty()) return wrap(value);
      }
    }
    throw new IOException("回包里没有图片/视频地址：" + clip(response.toString(), 160));
  }

  private static JSONObject wrap(String value) throws Exception {
    String v = value;
    if (v.startsWith("data:")) {
      int comma = v.indexOf(',');
      if (comma > 0) v = v.substring(comma + 1);
    }
    if (v.startsWith("http://") || v.startsWith("https://")) return new JSONObject().put("url", v);
    return new JSONObject().put("b64_json", v);
  }

  // ======================= 小工具 =======================

  private static JSONObject obj() {
    return new JSONObject();
  }

  private static void reorder(List<Attempt> attempts, String path) {
    List<Attempt> hit = new ArrayList<Attempt>();
    for (int i = attempts.size() - 1; i >= 0; i--) {
      if (attempts.get(i).path.equals(path)) {
        hit.add(0, attempts.remove(i));
      }
    }
    attempts.addAll(0, hit);
  }

  private static String firstString(JSONObject o, String... keys) {
    if (o == null) return "";
    for (String key : keys) {
      String value = o.optString(key, "");
      if (!value.isEmpty() && !"null".equals(value)) return value;
    }
    return "";
  }

  private static String digits(String value, int fallback) {
    String d = value == null ? "" : value.replaceAll("[^0-9]", "");
    return d.isEmpty() ? String.valueOf(fallback) : d;
  }

  private static String brief(Exception e) {
    String m = e.getMessage();
    if (m == null || m.isEmpty()) return e.getClass().getSimpleName();
    return clip(m, 120);
  }

  private static String join(List<String> items, int max) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < items.size() && i < max; i++) {
      if (out.length() > 0) out.append("；");
      out.append(items.get(i));
    }
    if (items.size() > max) out.append("；另有 ").append(items.size() - max).append(" 种也不通");
    return out.toString();
  }

  private static String clip(String s, int max) {
    if (s == null) return "";
    return s.length() <= max ? s : s.substring(0, max) + "…";
  }
}
