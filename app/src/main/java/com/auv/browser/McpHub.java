package com.auv.browser;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/** 多 MCP 服务器管理：配置存 prefs，令牌走 SecretStore。 */
final class McpHub {
  static final String KEY = "mcp.servers";

  static final class Server {
    String name = "";
    String url = "";
    String token = "";
    boolean enabled = true;

    JSONObject toJson() {
      JSONObject o = new JSONObject();
      try {
        o.put("name", name).put("url", url).put("enabled", enabled);
      } catch (Exception ignored) {}
      return o;
    }

    String slug() {
      String s = name.replaceAll("[^A-Za-z0-9_]", "_");
      return s.isEmpty() ? "mcp" : s;
    }
  }

  static List<Server> load(SharedPreferences prefs) {
    ArrayList<Server> list = new ArrayList<>();
    try {
      JSONArray a = new JSONArray(prefs.getString(KEY, "[]"));
      for (int i = 0; i < a.length(); i++) {
        JSONObject o = a.getJSONObject(i);
        Server s = new Server();
        s.name = o.optString("name", "MCP" + (i + 1));
        s.url = o.optString("url", "");
        s.enabled = o.optBoolean("enabled", true);
        try { s.token = SecretStore.get(prefs, "mcp.t." + s.name); } catch (Exception ignored) {}
        if (!s.url.isEmpty()) list.add(s);
      }
    } catch (Exception ignored) {}
    if (list.isEmpty()) {
      String url = prefs.getString("mcp.url", "");
      if (!url.isEmpty()) {
        Server s = new Server();
        s.name = "默认";
        s.url = url;
        try { s.token = SecretStore.get(prefs, "mcp.token"); } catch (Exception ignored) {}
        list.add(s);
      }
    }
    return list;
  }

  static void save(SharedPreferences prefs, List<Server> list) {
    JSONArray a = new JSONArray();
    SharedPreferences.Editor edit = prefs.edit();
    for (Server s : list) {
      a.put(s.toJson());
      try { SecretStore.put(edit, "mcp.t." + s.name, s.token); } catch (Exception ignored) {}
    }
    edit.putString(KEY, a.toString()).apply();
  }

  static void remove(SharedPreferences prefs, List<Server> list, int index) {
    if (index < 0 || index >= list.size()) return;
    String name = list.get(index).name;
    list.remove(index);
    SharedPreferences.Editor edit = prefs.edit();
    edit.remove("mcp.t." + name);
    JSONArray a = new JSONArray();
    for (Server s : list) a.put(s.toJson());
    edit.putString(KEY, a.toString()).apply();
  }
}
