package com.auv.browser;

import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;

/** 登录 / 注册 / 账号状态。云地址写死在包里，用户不填地址。 */
final class AccountPage {
  private final MainActivity app;

  AccountPage(MainActivity app) {
    this.app = app;
  }

  void show() {
    if (Cloud.loggedIn(app)) signedIn();
    else form();
  }

  private EditText input(LinearLayout panel, String hint, boolean secret) {
    EditText field = new EditText(app);
    field.setHint(hint);
    field.setSingleLine();
    field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    field.setPadding(app.dp(12), app.dp(12), app.dp(12), app.dp(12));
    field.setBackground(roundRect(0xfff3f5f4, app.dp(10)));
    if (secret) field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    else field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
    if (!(Cloud.user(app).isEmpty()) && !secret) field.setText(Cloud.user(app));
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    params.setMargins(0, 0, 0, app.dp(10));
    panel.addView(field, params);
    return field;
  }

  private TextView label(LinearLayout panel, String text, int size, int color, boolean bold) {
    TextView view = new TextView(app);
    view.setText(text);
    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
    view.setTextColor(color);
    view.setLineSpacing(app.dp(3), 1f);
    if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    params.setMargins(0, 0, 0, app.dp(8));
    panel.addView(view, params);
    return view;
  }

  private LinearLayout formPanel() {
    LinearLayout panel = new LinearLayout(app);
    panel.setOrientation(LinearLayout.VERTICAL);
    panel.setPadding(app.dp(20), app.dp(18), app.dp(20), app.dp(6));
    panel.setBackgroundColor(0xffffffff);
    return panel;
  }

  private void form() {
    LinearLayout panel = formPanel();
    label(panel, "登录 auv", 20, 0xff1f2a28, true);
    label(panel, "书签自动云端备份，换手机登同一个账号就能取回。", 12, 0xff7b8a86, false);
    EditText name = input(panel, "用户名（3-24 位）", false);
    EditText pass = input(panel, "密码（至少 6 位）", true);

    AlertDialog dialog = new AlertDialog.Builder(app).setView(panel)
        .setPositiveButton("登录", null)
        .setNeutralButton("注册新账号", null)
        .setNegativeButton("取消", null)
        .create();
    dialog.setOnShowListener(x -> {
      Button login = dialog.getButton(Dialog.BUTTON_POSITIVE);
      Button signup = dialog.getButton(Dialog.BUTTON_NEUTRAL);
      login.setOnClickListener(v -> submit(dialog, name, pass, false));
      signup.setOnClickListener(v -> submit(dialog, name, pass, true));
    });
    dialog.show();
    Button login = dialog.getButton(Dialog.BUTTON_POSITIVE);
    Button signup = dialog.getButton(Dialog.BUTTON_NEUTRAL);
    if (login != null) style(login, 0xff2e7d6b, 0xffffffff);
    if (signup != null) style(signup, 0xffeef2f0, 0xff2e7d6b);
  }

  private void style(Button button, int background, int text) {
    button.setAllCaps(false);
    button.setTextColor(text);
    button.setBackground(roundRect(background, app.dp(10)));
  }

  private GradientDrawable roundRect(int color, int radius) {
    GradientDrawable shape = new GradientDrawable();
    shape.setColor(color);
    shape.setCornerRadius(radius);
    return shape;
  }

  private void submit(AlertDialog dialog, EditText name, EditText pass, boolean register) {
    String username = name.getText().toString().trim();
    String password = pass.getText().toString();
    if (username.length() < 3) { name.setError("至少 3 位"); return; }
    if (password.length() < 6) { pass.setError("至少 6 位"); return; }

    dialog.getButton(Dialog.BUTTON_POSITIVE).setEnabled(false);
    dialog.getButton(Dialog.BUTTON_NEUTRAL).setEnabled(false);
    app.message(register ? "正在注册…" : "正在登录…");

    app.request(() -> {
      JSONObject reply = register ? Cloud.register(app, username, password)
          : Cloud.login(app, username, password);
      String token = reply.optString("token", "");
      if (token.isEmpty()) throw new java.io.IOException("服务没有返回令牌");
      JSONObject user = reply.optJSONObject("user");
      Cloud.saveSession(app, token, user == null ? username : user.optString("username", username));
      return Cloud.sync(app);
    }, count -> {
      dialog.dismiss();
      String result = register ? "注册成功，已登录" : "登录成功";
      app.message(count >= 0 ? result + "，书签 " + count + " 条"
          : result + "，书签同步失败。" + Cloud.lastError());
      app.refreshAccountLabel();
      app.afterLogin();
    }, error -> {
      dialog.getButton(Dialog.BUTTON_POSITIVE).setEnabled(true);
      dialog.getButton(Dialog.BUTTON_NEUTRAL).setEnabled(true);
      app.message((register ? "注册失败：" : "登录失败：") + error);
      Cloud.clearLastError();
    });
  }

  private void signedIn() {
    LinearLayout panel = formPanel();
    label(panel, Cloud.user(app), 22, 0xff1f2a28, true);
    TextView info = new TextView(app);
    info.setText("本地书签 " + app.db.bookmarkCount() + " 条"
        + "\n最近同步 " + (Cloud.lastError().isEmpty() ? "正常" : Cloud.lastError()));
    info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    info.setTextColor(0xff7b8a86);
    info.setLineSpacing(app.dp(4), 1f);
    info.setPadding(0, app.dp(6), 0, app.dp(14));
    panel.addView(info, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    Button sync = new Button(app);
    sync.setText("立即同步");
    sync.setAllCaps(false);
    sync.setTextColor(0xffffffff);
    sync.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    sync.setBackground(roundRect(0xff2e7d6b, app.dp(10)));
    LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, app.dp(46));
    buttonParams.setMargins(0, 0, 0, app.dp(10));
    panel.addView(sync, buttonParams);

    Button out = new Button(app);
    out.setText("退出登录");
    out.setAllCaps(false);
    out.setTextColor(0xff2e7d6b);
    out.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    out.setBackground(roundRect(0xffeef2f0, app.dp(10)));
    panel.addView(out, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, app.dp(46)));

    AlertDialog dialog = new AlertDialog.Builder(app).setView(panel)
        .setNegativeButton("关闭", null).create();
    dialog.show();
    sync.setOnClickListener(v -> {
      app.message("正在同步书签");
      Cloud.syncNow(app);
      dialog.dismiss();
    });
    out.setOnClickListener(v -> new AlertDialog.Builder(app)
        .setMessage("退出后 AI 功能会不可用，书签留在本机也能保留。")
        .setPositiveButton("退出", (x, y) -> {
          Cloud.logout(app);
          Cloud.clearSession(app);
          app.refreshAccountLabel();
          app.message("已退出登录");
        }).setNegativeButton("取消", null).show());
  }
}