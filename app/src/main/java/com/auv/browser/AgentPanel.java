package com.auv.browser;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;

/** Agent 面板：对话 + 动作日志 + 图片预览。 */
final class AgentPanel implements AgentEngine.Sink {
  private final MainActivity app;
  private final FrameLayout overlay;
  private final LinearLayout log;
  private final ScrollView scroll;
  private final EditText input;
  private final Button send;
  private final Button attach;
  private final TextView attachmentStatus;
  private final CheckBox webToggle;
  private final CheckBox mcpToggle;
  private final CheckBox visionToggle;
  private final CheckBox sandboxToggle;
  private final Spinner sandboxRuntime;
  private final AgentEngine engine;
  private final LinearLayout column;
  private FrameLayout.LayoutParams sheetParams;
  private boolean running;
  private TextView statusRow;
  private int rows;

  AgentPanel(MainActivity app) {
    this.app = app;
    this.engine = new AgentEngine(app, this);

    overlay = new FrameLayout(app);
    overlay.setBackgroundColor(0x00000000);

    column = new LinearLayout(app);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setBackground(app.rounded(0xfffcfdfb, 22));
    column.setClickable(true);
    if (android.os.Build.VERSION.SDK_INT >= 21) column.setElevation(app.dp(18));

    int screenH = app.getResources().getDisplayMetrics().heightPixels;
    sheetParams = new FrameLayout.LayoutParams(-1, Math.round(screenH * 0.56f));
    sheetParams.gravity = Gravity.BOTTOM;
    sheetParams.setMargins(app.dp(8), 0, app.dp(8), app.dp(10));
    overlay.addView(column, sheetParams);

    LinearLayout handleWrap = new LinearLayout(app);
    handleWrap.setGravity(Gravity.CENTER);
    handleWrap.setGravity(Gravity.CENTER | Gravity.BOTTOM);
    handleWrap.setPadding(0, app.dp(6), 0, app.dp(10));
    handleWrap.setMinimumHeight(app.dp(56));
    View handle = new View(app);
    handle.setBackground(app.rounded(0xffc3d2cb, 3));
    handleWrap.addView(handle, new LinearLayout.LayoutParams(app.dp(44), app.dp(5)));
    column.addView(handleWrap);
    handleWrap.setOnTouchListener(new View.OnTouchListener() {
      private float startRawY;
      private int startHeight;
      private boolean dragging;

      @Override public boolean onTouch(View v, android.view.MotionEvent event) {
        switch (event.getActionMasked()) {
          case android.view.MotionEvent.ACTION_DOWN:
            startRawY = event.getRawY();
            startHeight = sheetParams.height;
            dragging = false;
            return true;
          case android.view.MotionEvent.ACTION_MOVE: {
            float dy = startRawY - event.getRawY();
            if (!dragging && Math.abs(dy) < app.dp(4)) return true;
            dragging = true;
            int max = app.getResources().getDisplayMetrics().heightPixels - app.dp(90);
            int next = (int) (startHeight + dy);
            next = Math.max(app.dp(240), Math.min(max, next));
            sheetParams.height = next;
            column.setLayoutParams(sheetParams);
            return true;
          }
          case android.view.MotionEvent.ACTION_UP:
          case android.view.MotionEvent.ACTION_CANCEL:
            if (!dragging) {
              int screenH = app.getResources().getDisplayMetrics().heightPixels;
              if (sheetParams.height < screenH * 0.7f) snap(2);
              else snap(1);
            }
            dragging = false;
            return true;
          default:
            return false;
        }
      }
    });

    LinearLayout header = new LinearLayout(app);
    header.setGravity(Gravity.CENTER_VERTICAL);
    header.setPadding(app.dp(16), app.dp(10), app.dp(10), app.dp(6));
    LinearLayout titles = new LinearLayout(app);
    titles.setOrientation(LinearLayout.VERTICAL);
    titles.setPadding(app.dp(2), 0, 0, 0);
    TextView title = new TextView(app);
    title.setText("auv AI");
    title.setTextColor(0xff182a27);
    title.setTextSize(17);
    titles.addView(title);
    TextView subtitle = new TextView(app);
    subtitle.setText(modelLine());
    subtitle.setTextSize(10);
    subtitle.setTextColor(0xff7b8a86);
    titles.addView(subtitle);
    statusRow = new TextView(app);
    statusRow.setTextSize(11);
    statusRow.setTextColor(0xff1f6b58);
    statusRow.setVisibility(View.GONE);
    titles.addView(statusRow);
    titles.setOnClickListener(v -> app.provider());
    header.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));
    Button clear = app.control("清空", "清空对话", this::clear);
    header.addView(clear, new LinearLayout.LayoutParams(app.dp(52), app.dp(40)));
    Button close = app.control("关闭", "关闭面板", this::hide);
    header.addView(close, new LinearLayout.LayoutParams(app.dp(52), app.dp(40)));
    column.addView(header);

    LinearLayout switches = new LinearLayout(app);
    switches.setGravity(Gravity.CENTER_VERTICAL);
    switches.setPadding(app.dp(12), 0, app.dp(12), app.dp(4));
    webToggle = new CheckBox(app);
    webToggle.setText("操作网页");
    webToggle.setTextSize(12);
    webToggle.setChecked(true);
    webToggle.setTextColor(0xff235e51);
    mcpToggle = new CheckBox(app);
    mcpToggle.setText("MCP 工具");
    mcpToggle.setTextSize(12);
    mcpToggle.setChecked(true);
    mcpToggle.setTextColor(0xff235e51);
    visionToggle = new CheckBox(app);
    visionToggle.setText("看画面");
    visionToggle.setTextSize(12);
    visionToggle.setChecked(true);
    visionToggle.setTextColor(0xff235e51);
    sandboxToggle = new CheckBox(app);
    sandboxToggle.setText("沙盒");
    sandboxToggle.setTextSize(12);
    sandboxToggle.setTextColor(0xff235e51);
    sandboxToggle.setChecked(Cloud.loggedIn(app) && app.prefs.getBoolean("sandbox.enabled", true));
    sandboxToggle.setOnCheckedChangeListener((button, checked) -> {
      if (checked && !Cloud.loggedIn(app)) {
        button.setChecked(false);
        app.message("登录 auv 账号后才能使用沙盒");
      } else if (checked) {
        app.prefs.edit().putBoolean("sandbox.enabled", true).apply();
      } else {
        app.prefs.edit().putBoolean("sandbox.enabled", false).apply();
      }
    });
    switches.addView(webToggle, new LinearLayout.LayoutParams(0, -2, 1));
    switches.addView(mcpToggle, new LinearLayout.LayoutParams(0, -2, 1));
    switches.addView(visionToggle, new LinearLayout.LayoutParams(0, -2, 1));
    switches.addView(sandboxToggle, new LinearLayout.LayoutParams(0, -2, 1));
    column.addView(switches);

    sandboxRuntime = new Spinner(app);
    String[] runtimeLabels = {"环境：自动", "Python", "Node.js", "Java", "Go", "Rust", "PHP"};
    String[] runtimeValues = {"auto", "python", "node", "java", "go", "rust", "php"};
    ArrayAdapter<String> runtimeAdapter = new ArrayAdapter<>(app, android.R.layout.simple_spinner_item, runtimeLabels);
    runtimeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
    sandboxRuntime.setAdapter(runtimeAdapter);
    sandboxRuntime.setSelection(app.prefs.getInt("sandbox.runtime.index", 0));
    sandboxRuntime.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
      @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
        app.prefs.edit().putInt("sandbox.runtime.index", position).apply();
      }
      @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
    });
    column.addView(sandboxRuntime, new LinearLayout.LayoutParams(-1, app.dp(40)));

    scroll = new ScrollView(app);
    log = new LinearLayout(app);
    log.setOrientation(LinearLayout.VERTICAL);
    log.setPadding(app.dp(6), app.dp(4), app.dp(6), app.dp(8));
    scroll.addView(log, new FrameLayout.LayoutParams(-1, -2));
    column.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

    LinearLayout bottom = new LinearLayout(app);
    bottom.setGravity(Gravity.BOTTOM);
    bottom.setPadding(app.dp(10), app.dp(4), app.dp(10), app.dp(8));
    LinearLayout composer = new LinearLayout(app);
    composer.setOrientation(LinearLayout.VERTICAL);
    attachmentStatus = new TextView(app);
    attachmentStatus.setTextSize(11);
    attachmentStatus.setTextColor(0xff526660);
    attachmentStatus.setVisibility(View.GONE);
    composer.addView(attachmentStatus,new LinearLayout.LayoutParams(-1,-2));
    input = new EditText(app);
    input.setHint("让 auv 去做：写文章排版、签到、生图…");
    input.setTextSize(14);
    input.setTextColor(0xff182a27);
    input.setHintTextColor(0xff7b8a86);
    input.setSelectAllOnFocus(false);
    input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
    input.setMinLines(1);
    input.setMaxLines(4);
    input.setBackground(app.rounded(0xffedf3ef, 18));
    input.setPadding(app.dp(14), app.dp(8), app.dp(14), app.dp(8));
    LinearLayout inputRow = new LinearLayout(app);
    inputRow.setGravity(Gravity.BOTTOM);
    inputRow.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
    attach = app.control("＋", "附加沙盒输入文件", () -> {
      if (!Cloud.loggedIn(app)) { app.message("请先登录 auv 账号"); return; }
      if (!sandboxToggle.isChecked()) { app.message("请先勾选 AI 面板里的沙盒开关"); return; }
      app.pickSandboxFile();
    });
    LinearLayout.LayoutParams attachParams = new LinearLayout.LayoutParams(app.dp(44),app.dp(44));
    attachParams.setMargins(app.dp(6),0,0,0);
    inputRow.addView(attach,attachParams);
    send = app.control("发送", "发送指令", this::submit);
    send.setTextColor(0xffffffff);
    send.setBackground(app.rounded(0xff235e51, 20));
    LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(app.dp(64), app.dp(44));
    sendParams.setMargins(app.dp(8), 0, 0, 0);
    inputRow.addView(send, sendParams);
    composer.addView(inputRow,new LinearLayout.LayoutParams(-1,-2));
    bottom.addView(composer,new LinearLayout.LayoutParams(0,-2,1));
    column.addView(bottom);

    addRow("直接说事：打开某站、找到签到按钮点掉、把这篇稿子排成小标题加粗列表、生成一张图。我会先看页面再动手，动完回读确认。", 0xff526660, 12, 10);
    addRow("建议选支持工具调用和看图能力的模型（gpt-4o、claude-3.5-sonnet、gemini-2.0-flash、qwen-vl-max 一类）；纯文本模型会自动退化为靠元素编号操作。", 0xff8a6a20, 11, 10);
  }

  @Override public void step(String text) {
    app.runOnUiThread(() -> {
      if (statusRow == null) return;
      if (text == null || text.isEmpty()) { statusRow.setVisibility(View.GONE); return; }
      statusRow.setText("● " + text);
      statusRow.setVisibility(View.VISIBLE);
      if ("完成".equals(text) || "已停止".equals(text) || "失败".equals(text)) {
        statusRow.postDelayed(() -> statusRow.setVisibility(View.GONE), 5000);
      }
    });
  }

  /** 面板高度三档：小、中、大。 */
  void snap(int level) {
    int screenH = app.getResources().getDisplayMetrics().heightPixels;
    float ratio = level == 0 ? 0.36f : level == 1 ? 0.56f : 0.86f;
    sheetParams.height = Math.round(screenH * ratio);
    column.setLayoutParams(sheetParams);
  }

  private String modelLine() {
    String model = app.prefs.getString("ai.model", "");
    String image = app.prefs.getString("ai.image.model", "");
    if (model.isEmpty()) return "未配置模型 · 点这里设置";
    return model + (image.isEmpty() ? "" : "  ·  生图 " + image) + "  ·  点这里换";
  }

  boolean isShowing() {
    return overlay.getParent() != null;
  }

  void show() {
    ViewGroup parent = app.root;
    if (overlay.getParent() == parent) return;
    parent.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
    overlay.setAlpha(0f);
    overlay.animate().alpha(1f).setDuration(160).start();
    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
  }

  /** 收起面板：停掉正在跑的动作，但保留对话上下文，再次打开接着聊。 */
  void hide() {
    if (running) app.message("AI 正在后台工作；点悬浮 AI 可查看进度，通知栏可停止");
    ViewGroup parent = (ViewGroup) overlay.getParent();
    if (parent != null) parent.removeView(overlay);
  }

  void reset() {
    clear();
  }

  private void clear() {
    engine.stop();
    engine.reset();
    engine.clearSandboxFiles();
    engine.clearSandboxArtifacts();
    attachmentStatus.setVisibility(View.GONE);
    log.removeAllViews();
    rows = 0;
    running = false;
    send.setText("发送");
    addRow("已清空对话。", 0xff526660, 12, 10);
  }

  private void submit() {
    if (running) {
      engine.stop();
      running = false;
      send.setText("发送");
      addRow("已请求停止。", 0xffa52630, 12, 10);
      return;
    }
    String text = input.getText().toString().trim();
    if (text.isEmpty()) return;
    if (app.prefs.getString("ai.url", "").isEmpty()) {
      app.provider();
      return;
    }
    input.setText("");
    addRow("你：" + text, 0xff182a27, 14, 10);
    if (engine.hasSandboxFiles()) addRow("本轮可供沙盒使用 " + engine.sandboxFileCount() + " 个附件（只有沙盒执行时才上传）",0xff526660,11,18);
    running = true;
    send.setText("停止");
    engine.webEnabled = webToggle.isChecked();
    engine.mcpEnabled = mcpToggle.isChecked();
    engine.visionEnabled = visionToggle.isChecked();
    engine.sandboxEnabled = sandboxToggle.isChecked();
    String[] runtimeValues = {"auto", "python", "node", "java", "go", "rust", "php"};
    engine.sandboxRuntime = runtimeValues[Math.max(0, Math.min(sandboxRuntime.getSelectedItemPosition(), runtimeValues.length - 1))];
    engine.submit(text);
  }

  void setSandboxEnabled(boolean enabled) {
    sandboxToggle.setChecked(enabled && Cloud.loggedIn(app));
  }

  void addSandboxFile(Uri uri) {
    try {
      String name = "input";
      android.database.Cursor c = app.getContentResolver().query(uri,new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null);
      if(c!=null) try { if(c.moveToFirst()) { String n=c.getString(0); if(n!=null&&!n.isEmpty()) name=n; } } finally { c.close(); }
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      try (java.io.InputStream in=app.getContentResolver().openInputStream(uri)) {
        if(in==null) throw new java.io.IOException("无法读取文件");
        byte[] buf=new byte[8192]; int n;
        while((n=in.read(buf))>=0) { if(out.size()+n>20*1024*1024) throw new java.io.IOException("单个文件超过 20 MB"); out.write(buf,0,n); }
      }
      engine.addSandboxFile(name,out.toByteArray());
      attachmentStatus.setText("沙盒附件："+engine.sandboxFileCount()+" 个 · 点＋继续添加 · 点此清除");
      attachmentStatus.setVisibility(View.VISIBLE);
      attachmentStatus.setOnClickListener(v->{engine.clearSandboxFiles();attachmentStatus.setVisibility(View.GONE);});
    } catch(Exception e) { app.message("添加沙盒附件失败："+e.getMessage()); }
  }

  private void addArtifact(String name,String path,int size) {
    LinearLayout card=new LinearLayout(app);
    card.setGravity(Gravity.CENTER_VERTICAL);
    card.setPadding(app.dp(10),app.dp(8),app.dp(8),app.dp(8));
    card.setBackground(app.rounded(0xffeef4f0,10));
    LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
    params.setMargins(app.dp(8),app.dp(5),app.dp(8),app.dp(5));
    TextView label=new TextView(app);
    label.setText("文件 · "+name+" · "+Math.max(1,size/1024)+" KB");
    label.setTextSize(12);label.setTextColor(0xff182a27);
    card.addView(label,new LinearLayout.LayoutParams(0,-2,1));
    Button save=app.control("保存","保存沙盒产物",()->saveArtifact(name,path));
    card.addView(save,new LinearLayout.LayoutParams(app.dp(64),app.dp(38)));
    log.addView(card,params);rows++;
    scroll.post(()->scroll.fullScroll(View.FOCUS_DOWN));
  }

  private void saveArtifact(String name,String path) {
    try {
      Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT);
      intent.addCategory(Intent.CATEGORY_OPENABLE);intent.setType("application/octet-stream");
      intent.putExtra(Intent.EXTRA_TITLE,name);
      app.pendingSandboxArtifact=path;
      app.startActivityForResult(intent,MainActivity.PICK_SANDBOX_SAVE);
    } catch(Exception e) { app.message("无法保存产物："+e.getMessage()); }
  }

  private void addRow(String text, int color, float size, int padLeft) {
    TextView view = new TextView(app);
    view.setText(text);
    view.setTextColor(color);
    view.setTextSize(size);
    view.setTextIsSelectable(true);
    view.setPadding(app.dp(padLeft), app.dp(4), app.dp(10), app.dp(4));
    log.addView(view, new LinearLayout.LayoutParams(-1, -2));
    rows++;
    while (rows > 60) {
      log.removeViewAt(0);
      rows--;
    }
    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
  }

  private void addImage(String path) {
    try {
      final android.graphics.Bitmap bitmap = decode(path);
      if (bitmap == null) return;
      ImageView view = new ImageView(app);
      view.setAdjustViewBounds(true);
      view.setScaleType(ImageView.ScaleType.FIT_START);
      view.setImageBitmap(bitmap);
      view.setPadding(app.dp(10), app.dp(6), app.dp(10), app.dp(6));
      view.setOnClickListener(v -> {
        ImageView big = new ImageView(app);
        big.setImageBitmap(bitmap);
        big.setAdjustViewBounds(true);
        new AlertDialog.Builder(app).setTitle(path.substring(path.lastIndexOf('/') + 1))
            .setView(big).setPositiveButton("关闭", null).show();
      });
      log.addView(view, new LinearLayout.LayoutParams(-1, -2));
      rows++;
      scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    } catch (Exception ignored) {
    }
  }

  /** content:// 和普通文件都能解出位图。 */
  private android.graphics.Bitmap decode(String path) {
    try {
      if (path != null && path.startsWith("content://")) {
        try (java.io.InputStream in = app.getContentResolver().openInputStream(android.net.Uri.parse(path))) {
          return in == null ? null : BitmapFactory.decodeStream(in);
        }
      }
      return BitmapFactory.decodeFile(path);
    } catch (Exception e) {
      return null;
    }
  }

  @Override public void video(String path) {
    app.runOnUiThread(() -> addVideo(path));
  }

  /** 视频卡片：缩略图 + 播放按钮，点一下直接用系统播放器打开。 */
  private void addVideo(String path) {
    String name = path == null ? "视频" : path.substring(path.lastIndexOf('/') + 1);
    LinearLayout card = new LinearLayout(app);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(app.rounded(0xffeef4f0, 14));
    card.setPadding(app.dp(10), app.dp(8), app.dp(10), app.dp(8));
    LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
    cardParams.setMargins(app.dp(8), app.dp(6), app.dp(8), app.dp(6));

    android.graphics.Bitmap frame = videoFrame(path);
    if (frame != null) {
      ImageView preview = new ImageView(app);
      preview.setAdjustViewBounds(true);
      preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
      preview.setImageBitmap(frame);
      preview.setOnClickListener(v -> openMedia(path, "video/mp4"));
      card.addView(preview, new LinearLayout.LayoutParams(-1, app.dp(180)));
    }

    TextView title = new TextView(app);
    title.setText("▶ " + name);
    title.setTextSize(12);
    title.setTextColor(0xff1f6b58);
    title.setPadding(0, app.dp(6), 0, app.dp(6));
    card.addView(title);

    LinearLayout actions = new LinearLayout(app);
    actions.setOrientation(LinearLayout.HORIZONTAL);
    Button play = app.control("播放", "用系统播放器打开", () -> openMedia(path, "video/mp4"));
    play.setTextColor(0xffffffff);
    play.setBackground(app.rounded(0xff235e51, 16));
    Button copy = app.control("复制路径", "复制视频路径", () -> {
      android.content.ClipboardManager cm =
          (android.content.ClipboardManager) app.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
      if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("视频", path));
      app.message("已复制：" + path);
    });
    actions.addView(play, new LinearLayout.LayoutParams(0, app.dp(38), 1));
    LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(0, app.dp(38), 1);
    copyParams.setMargins(app.dp(8), 0, 0, 0);
    actions.addView(copy, copyParams);
    card.addView(actions);

    card.setOnClickListener(v -> openMedia(path, "video/mp4"));
    log.addView(card, cardParams);
    rows++;
    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
  }

  private android.graphics.Bitmap videoFrame(String path) {
    android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
    try {
      if (path.startsWith("content://")) retriever.setDataSource(app, android.net.Uri.parse(path));
      else retriever.setDataSource(path);
      return retriever.getFrameAtTime(0);
    } catch (Exception e) {
      return null;
    } finally {
      try { retriever.release(); } catch (Exception ignored) { }
    }
  }

  /** 播放 / 预览：content:// 直接给系统，file:// 走 FileProvider 授权。 */
  private void openMedia(String path, String mime) {
    try {
      android.net.Uri uri;
      if (path.startsWith("content://")) {
        uri = android.net.Uri.parse(path);
      } else {
        java.io.File file = new java.io.File(path);
        if (!file.exists()) { app.message("文件已不在了：" + path); return; }
        uri = androidx.core.content.FileProvider.getUriForFile(app, app.getPackageName() + ".downloads", file);
      }
      android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
      intent.setDataAndType(uri, mime);
      intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
          | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
      app.startActivity(intent);
    } catch (Exception e) {
      app.message("没有能打开它的应用：" + e.getMessage());
    }
  }

  // ---------- AgentEngine.Sink ----------

  @Override public void line(String kind, String text) {
    app.runOnUiThread(() -> {
      switch (kind) {
        case "ai": addRow(text, 0xff182a27, 14, 10); break;
        case "tool": addRow("▸ " + text, 0xff235e51, 12, 18); break;
        case "result": addRow("  " + text, 0xff6d7c78, 11, 26); break;
        case "warn": addRow(text, 0xffa52630, 12, 10); break;
        case "todo": addRow(text, 0xff3f4f7a, 12, 16); break;
        default: addRow(text, 0xff526660, 11, 10); break;
      }
    });
  }

  @Override public void image(String path) {
    app.runOnUiThread(() -> addImage(path));
  }

  @Override public void artifact(String name,String path,int size) {
    app.runOnUiThread(() -> addArtifact(name,path,size));
  }

  @Override public void finished() {
    app.runOnUiThread(() -> {
      running = false;
      send.setText("发送");
    });
  }

  @Override public void failed(String message) {
    app.runOnUiThread(() -> {
      running = false;
      send.setText("发送");
      addRow("失败：" + message, 0xffa52630, 12, 10);
    });
  }

  @Override public void toast(String message) {
    app.runOnUiThread(() -> app.message(message));
  }
}
