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

  static JSONObject image(String base, String token, String model, String prompt, String size, String override) throws Exception {
    String root = base.replaceAll("/+$", "");
    String dim = size == null || size.isEmpty() ? "1024x1024" : size;

    List<String> errors = new ArrayList<String>();
    List<Attempt> attempts = imageAttempts(model, prompt, dim, root);

    // 用户手填的路径优先，其次是上次成功的，最后才是默认顺序
    if (override != null && !override.trim().isEmpty()) reorder(attempts, override.trim());
    else if (!imageRoute.isEmpty()) reorder(attempts, imageRoute);

    for (Attempt attempt : attempts) {
      try {
        JSONObject reply = ServiceClient.rawPost(root + attempt.path, token, attempt.body, 240000);
        JSONObject media = attempt.chat ? fromChat(reply) : normalize(reply);
        media.put("_route", attempt.path);
        imageRoute = attempt.path;
        return media;
      } catch (Exception e) {
        errors.add(attempt.path + " → " + brief(e));
      }
    }
    throw new IOException("试过 " + attempts.size() + " 种生图写法都不通：" + join(errors, 4));
  }

  private static List<Attempt> imageAttempts(String model, String prompt, String dim, String root) throws Exception {
    List<Attempt> out = new ArrayList<Attempt>();
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt).put("n", 1).put("size", dim), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt).put("n", 1).put("size", dim)
        .put("response_format", "b64_json"), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("input", prompt).put("n", 1).put("size", dim), false));
    out.add(new Attempt("/image/generations", obj()
        .put("model", model).put("prompt", prompt).put("n", 1).put("size", dim), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt)
        .put("generation_config", obj().put("number_of_images", 1).put("image_size", dim)), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt).put("num_images", 1)
        .put("aspect_ratio", "1:1"), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt).put("response_format", "url"), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt).put("aspect_ratio", "1:1"), false));
    out.add(new Attempt("/images/generations", obj()
        .put("model", model).put("prompt", prompt), false));
    out.add(new Attempt("/images/generate", obj()
        .put("model", model).put("prompt", prompt), false));
    // 部分中转（含 Gemini 兼容层）只认对话接口的 modalities
    out.add(new Attempt("/chat/completions", chatImageBody(model, prompt), true));
    if (!root.matches(".*/v1$")) {
      out.add(new Attempt("/v1/images/generations", obj()
          .put("model", model).put("prompt", prompt).put("n", 1).put("size", dim), false));
    }
    return out;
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
        JSONObject reply = ServiceClient.rawPost(root + attempt.path, token, attempt.body, 180000);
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
