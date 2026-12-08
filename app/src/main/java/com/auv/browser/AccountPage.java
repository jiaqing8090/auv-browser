package com.auv.browser;

import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;

/** 登录 / 注册 / 账号状态。 */
final class AccountPage {
  private final MainActivity app;

  AccountPage(MainActivity app) {
    this.app = app;
  }

  void show() {
    if (Cloud.loggedIn(app)) signedIn();
    else form();
  }

  private void form() {
    LinearLayout panel = app.form();
    EditText server = app.field(panel, "云服务地址，如 http://1.2.3.4:8770", Cloud.base(app), false);
    EditText name = app.field(panel, "用户名（3-24 位）", Cloud.user(app), false);
    EditText pass = app.field(panel, "密码（至少 6 位）", "", true);
    TextView hint = new TextView(app);
    hint.setText("登录后书签自动云端备份，换手机登录同一个账号就回来了。AI 功能需要登录后使用。");
    hint.setTextSize(11);
    hint.setTextColor(0xff7b8a86);
    hint.setGravity(Gravity.START);
    hint.setPadding(app.dp(4), app.dp(8), app.dp(4), app.dp(4));
    panel.addView(hint);

    AlertDialog dialog = new AlertDialog.Builder(app).setTitle("账号")
        .setView(panel).setPositiveButton("登录", null)
        .setNeutralButton("注册", null).setNegativeButton("取消", null).create();
    dialog.show();

    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v ->
        submit(dialog, server, name, pass, false));
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
        submit(dialog, server, name, pass, true));
  }

  private void submit(AlertDialog dialog, EditText server, EditText name, EditText pass, boolean register) {
    String url = server.getText().toString().trim().replaceAll("/+$", "");
    String username = name.getText().toString().trim();
    String password = pass.getText().toString();
    if (!url.startsWith("https://") && !url.startsWith("http://")) {
      server.setError("填完整的 http:// 或 https:// 地址");
      return;
    }
    if (username.length() < 3) { name.setError("至少 3 位"); return; }
    if (password.length() < 6) { pass.setError("至少 6 位"); return; }

    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
    app.message(register ? "正在注册…" : "正在登录…");

    app.request(() -> {
      Cloud.setBase(app, url);
      JSONObject reply = register ? Cloud.register(app, username, password)
          : Cloud.login(app, username, password);
      String token = reply.optString("token", "");
      if (token.isEmpty()) throw new java.io.IOException("服务没有返回令牌");
      JSONObject user = reply.optJSONObject("user");
      Cloud.saveSession(app, token, user == null ? username : user.optString("username", username));
      return Cloud.sync(app);
    }, count -> {
      dialog.dismiss();
      app.message((register ? "注册成功，已登录" : "登录成功") + "，书签 " + count + " 条");
      app.refreshAccountLabel();
      app.afterLogin();
    }, error -> {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
      app.message((register ? "注册失败：" : "登录失败：") + error);
    });
  }

  private void signedIn() {
    String text = "账号：" + Cloud.user(app)
        + "\n云服务：" + Cloud.base(app)
        + "\n本地书签：" + app.db.bookmarkCount() + " 条"
        + (Cloud.lastError().isEmpty() ? "" : "\n最近同步：" + Cloud.lastError());
    new AlertDialog.Builder(app).setTitle("账号")
        .setMessage(text)
        .setPositiveButton("立即同步", (d, w) -> {
          Cloud.syncNow(app);
          app.message("正在同步书签");
        })
        .setNeutralButton("退出登录", (d, w) -> new AlertDialog.Builder(app)
            .setMessage("退出后 AI 功能会不可用，书签保留在本机。")
            .setPositiveButton("退出", (x, y) -> {
              Cloud.logout(app);
              Cloud.clearSession(app);
              app.refreshAccountLabel();
              app.message("已退出登录");
            }).setNegativeButton("取消", null).show())
        .setNegativeButton("换账号", (d, w) -> {
          Cloud.clearSession(app);
          form();
        })
        .show();
  }
}
