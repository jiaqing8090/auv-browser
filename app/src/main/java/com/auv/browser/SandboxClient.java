package com.auv.browser;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

final class SandboxClient {
  static JSONObject run(Context context, String code, JSONArray files, String runtime) throws Exception {
    String url = Cloud.base(context) + "/api/sandbox/run";
    HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
    try {
      c.setConnectTimeout(12000);
      c.setReadTimeout(45000);
      c.setRequestMethod("POST");
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
      c.setRequestProperty("Accept", "application/json");
      c.setRequestProperty("Authorization", "Bearer " + Cloud.token(context));
      JSONObject body = new JSONObject().put("code", code).put("files", files).put("runtime", runtime);
      try (OutputStream out = c.getOutputStream()) {
        out.write(body.toString().getBytes(StandardCharsets.UTF_8));
      }
      int status = c.getResponseCode();
      InputStream stream = status >= 400 ? c.getErrorStream() : c.getInputStream();
      ByteArrayOutputStream raw = new ByteArrayOutputStream();
      if (stream != null) {
        try (InputStream in = stream) {
          byte[] buf = new byte[8192]; int n;
          while ((n = in.read(buf)) >= 0) {
            if (raw.size() + n > 64_000_000) throw new IOException("沙盒响应超过 64 MB");
            raw.write(buf, 0, n);
          }
        }
      }
      JSONObject result = new JSONObject(raw.toString("UTF-8"));
      if (status >= 400) throw new IOException(result.optString("error", "沙盒请求失败：HTTP " + status));
      return result;
    } finally { c.disconnect(); }
  }
}
