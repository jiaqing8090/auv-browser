package com.auv.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import org.json.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/** 账号与云同步：注册、登录、书签双向合并。 */
final class Cloud {
  /** 打包时写死，用户不用填地址。留空则走设置里的 cloud.url。 */
  static final String DEFAULT_BASE = "https://auv.1108.top";
  /** 备线：主域名 DNS/证书/防火墙出事时按序回退，写死不合用户输入。 */
  static final String[] FALLBACK_BASES = {"https://auv.1108.top"};
  private static final Handler handler = new Handler(Looper.getMainLooper());
  private static volatile String lastError = "";

  interface Callback {
    void ok(JSONObject body);
    void fail(String message);
  }

  static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
  }

  /** 云服务地址：写死在包里，旧版本填过的脏值一律不作数。 */
  static String base(Context c) {
    return DEFAULT_BASE;
  }

  /** 备线回退：主域名连不上时按 FALLBACK_BASES 顺序换线（请求层实现）。 */
  static String baseAt(int index) {
    return index < FALLBACK_BASES.length ? FALLBACK_BASES[index] : DEFAULT_BASE;
  }

  static void setBase(Context c, String url) {
    prefs(c).edit().remove("cloud.url").apply();
  }

  /** 把老版本残留的 cloud.url 脏值清掉，装新包首次启动自动执行。 */
  static void purgeLegacyBase(Context c) {
    SharedPreferences p = prefs(c);
    if (p.contains("cloud.url")) p.edit().remove("cloud.url").apply();
  }

  static String token(Context c) {
    try { return SecretStore.get(prefs(c), "cloud.token"); } catch (Exception e) { return ""; }
  }

  static String user(Context c) {
    return prefs(c).getString("cloud.user", "");
  }

  static boolean loggedIn(Context c) {
    return !token(c).isEmpty() && !base(c).isEmpty();
  }

  static void saveSession(Context c, String token, String username) {
    SharedPreferences.Editor edit = prefs(c).edit().putString("cloud.user", username);
    try { SecretStore.put(edit, "cloud.token", token); } catch (Exception ignored) {}
    edit.apply();
  }

  static void clearSession(Context c) {
    SharedPreferences.Editor edit = prefs(c).edit().remove("cloud.user");
    try { SecretStore.put(edit, "cloud.token", ""); } catch (Exception ignored) {}
    edit.apply();
  }

  /** 错误文案里带上实际请求的主机名，便于判断是域名失效还是网络问题。 */
  static String hostOf(String url) {
    try { return java.net.URI.create(url).getHost(); } catch (Exception e) { return url; }
  }

  static String lastError() { return lastError; }

  static void clearLastError() { lastError = ""; }

  // ---------------- 网络

  /** 返回 JSON，失败抛 IOException；错误文案已把服务端原话透传。 */
  private static JSONObject request(Context c, String path, String token, JSONObject body, int timeout) throws Exception {
    Exception last = null;
    for (int i = 0; i < FALLBACK_BASES.length; i++) {
      try { return requestAt(baseAt(i) + path, token, body, timeout); }
      catch (java.net.UnknownHostException e) { last = e; }
      catch (java.net.ConnectException e) { last = e; }
      catch (java.net.SocketTimeoutException e) { last = e; }
    }
    if (last != null) throw doneWith(last);
    throw new IOException("云服务不可用");
  }

  private static Exception doneWith(Exception e) {
    if (e instanceof java.net.UnknownHostException) return new IOException("无法解析服务器地址，检查网络或域名");
    if (e instanceof java.net.ConnectException) return new IOException("连接云服务失败，检查网络");
    return new IOException("连接或响应超时");
  }

  private static JSONObject requestAt(String url, String token, JSONObject body, int timeout) throws Exception {
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
      connection.setConnectTimeout(12000);
      connection.setReadTimeout(timeout);
      connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
      connection.setRequestProperty("Accept", "application/json");
      connection.setRequestProperty("User-Agent", "auv-android/" + android.os.Build.VERSION.SDK_INT);
      if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
      if (body != null) {
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        try (OutputStream out = connection.getOutputStream()) {
          out.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
      }
      int code = connection.getResponseCode();
      StringBuilder raw = new StringBuilder();
      InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
      if (stream != null) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
          String line;
          while ((line = reader.readLine()) != null) raw.append(line);
        }
      }
      if (raw.length() > 4_000_000) throw new IOException("服务响应过大");
      JSONObject reply;
      try { reply = new JSONObject(raw.length() == 0 ? "{}" : raw.toString()); }
      catch (JSONException e) { throw new IOException("服务返回的不是 JSON（HTTP " + code + "），可能命中了防火墙或错误页"); }
      if (code >= 400) throw new IOException(reply.optString("error", "HTTP " + code));
      return reply;
    } catch (javax.net.ssl.SSLException e) {
      throw new IOException("证书校验失败，接触到的站点不是云服务");
    } catch (java.net.UnknownHostException e) {
      throw new IOException("无法解析服务器地址 " + hostOf(url) + "，检查网络或域名");
    } catch (java.net.SocketTimeoutException e) {
      throw new IOException("连接或响应超时");
    } finally {
      if (connection != null) connection.disconnect();
    }
  }

  /** 查后台配置的最新版本信息 {version, url, notes}，仓库私有时也照常可用。 */
  static JSONObject updateInfo(Context c) throws Exception {
    return request(c, "/api/version", "", null, 8000);
  }

  /** 关于/赞助与更新共用一份公开元数据，后台保存后 App 实时读取。 */
  static JSONObject publicInfo(Context c) throws Exception {
    return request(c, "/api/version", "", null, 10000);
  }

  static JSONObject register(Context c, String username, String password) throws Exception {
    JSONObject body = new JSONObject().put("username", username).put("password", password)
        .put("device", android.os.Build.MODEL == null ? "Android" : android.os.Build.MODEL);
    return request(c, "/api/register", "", body, 20000);
  }

  static JSONObject login(Context c, String username, String password) throws Exception {
    JSONObject body = new JSONObject().put("username", username).put("password", password)
        .put("device", android.os.Build.MODEL == null ? "Android" : android.os.Build.MODEL);
    return request(c, "/api/login", "", body, 20000);
  }

  static JSONObject me(Context c) throws Exception {
    return request(c, "/api/me", token(c), null, 15000);
  }

  /** 后台下发的 AI 系统提示词（/api/me 的 ai.system_prompt）；取不到返回空串。 */
  static String aiPrompt(Context c) {
    try {
      JSONObject reply = me(c);
      JSONObject ai = reply.optJSONObject("ai");
      if (ai == null) return "";
      return ai.optString("system_prompt", "");
    } catch (Exception e) {
      return "";
    }
  }

  static JSONObject logout(Context c) {
    try { return request(c, "/api/logout", token(c), new JSONObject(), 10000); }
    catch (Exception e) { return null; }
  }

  // ---------------- 同步

  /** 上传本地改动后拉取云端全量；兼容旧服务的单页响应。 */
  static synchronized int sync(MainActivity app) {
    String session = token(app);
    if (session.isEmpty()) return -1;
    try {
      int reconciliation = 0;
      while (true) {
      JSONArray pending = app.db.dirtyBookmarks();
      int offset = 0;
      boolean pulling = false;
      int cloudCount = -1;
      int receivedCount = 0;
      String cursor = null;
      boolean more;
      do {
        boolean wasPulling = pulling;
        JSONArray batch = new JSONArray();
        if (!pulling) while (offset < pending.length() && batch.length() < 50) batch.put(pending.get(offset++));
        JSONObject body = new JSONObject().put("bookmarks", batch);
        if (!pulling) body.put("sync_only", true);
        if (cursor != null) body.put("cursor", cursor);
        JSONObject reply = request(app, "/api/sync", session, body, 40000);
        if (!session.equals(token(app))) return -1;
        JSONArray page = reply.getJSONArray("bookmarks");
        app.db.applyCloud(page);
        for (int i = 0; i < page.length(); i++) {
          JSONObject item = page.getJSONObject(i);
          if (!item.optBoolean("deleted", false) && item.optInt("deleted", 0) != 1) receivedCount++;
        }
        if (reply.has("bookmark_count")) cloudCount = reply.optInt("bookmark_count", -1);
        String next = reply.has("next_cursor") && !reply.isNull("next_cursor")
            ? reply.optString("next_cursor", "") : "";
        more = !next.isEmpty();
        if (more && next.equals(cursor)) throw new IOException("云端返回了重复的同步游标");
        cursor = more ? next : null;
        if (!pulling && offset >= pending.length()) {
          pulling = true;
          cursor = null;
          receivedCount = 0;
          more = true;
        }
        if (wasPulling && more && page.length() == 0)
          throw new IOException("云端分页没有返回数据，请重试");
      } while (offset < pending.length() || !pulling || more);
      app.db.clearSynced();
      int localCount = app.db.bookmarkCount();
      if (app.db.dirtyBookmarks().length() != 0) throw new IOException("仍有书签待同步，请重试");
      if (cloudCount < 0) cloudCount = receivedCount;
      if (localCount != cloudCount) {
        if (reconciliation == 0) {
          reconciliation++;
          app.db.markAllBookmarksDirty();
          continue;
        }
        throw new IOException("全量对账后仍不一致：本机 " + localCount + " 条，云端 " + cloudCount + " 条；本机书签已保留");
      }
      lastError = "";
      return localCount;
      }
    } catch (Exception e) {
      if (!session.equals(token(app))) return -1;
      lastError = e.getMessage() == null ? "同步失败" : e.getMessage();
      if (lastError.contains("登录已失效")) clearSession(app);
      return -1;
    }
  }

  /** 防抖同步：书签一变就排一次，1.5 秒内的多次变更合一次。 */
  private static final Runnable pending = new Runnable() {
    @Override public void run() {
      MainActivity app = current;
      if (app == null) return;
      app.request(() -> sync(app), count -> {
        if (count >= 0) app.onSynced(count);
        else if (!lastError.isEmpty()) app.onSyncFailed(lastError);
      }, error -> app.onSyncFailed(error));
    }
  };

  private static MainActivity current;

  static void scheduleSync(MainActivity app) {
    current = app;
    if (!loggedIn(app)) return;
    handler.removeCallbacks(pending);
    handler.postDelayed(pending, 1500);
  }

  /** 登录后立刻同步一次。 */
  static void syncNow(MainActivity app) {
    if (!loggedIn(app)) return;
    current = app;
    handler.removeCallbacks(pending);
    handler.post(pending);
  }
}
