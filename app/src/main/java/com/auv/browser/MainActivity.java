package com.auv.browser;

import android.app.*;import android.os.*;import android.content.*;import android.graphics.Color;import android.net.Uri;import android.view.*;import android.webkit.*;import android.widget.*;import android.text.InputType;import com.google.android.material.floatingactionbutton.FloatingActionButton;import java.io.*;import java.net.*;import java.util.*;import org.json.*;

public class MainActivity extends Activity {
  FrameLayout root; WebView web; EditText address; TextView status; BrowserDb db; AdBlocker adBlocker; LinearLayout aiPanel; SharedPreferences prefs;
  FrameLayout pages;
  final ArrayList<WebView> openTabs = new ArrayList<>();
  static final int PICK_FILE = 31;
  ValueCallback<Uri[]> fileChooser;
  View fullscreen;
  String home="https://www.google.com";
  public void onCreate(Bundle b){super.onCreate(b);db=new BrowserDb(this);adBlocker=new AdBlocker(this);prefs=getSharedPreferences("settings",0);blocking=prefs.getBoolean("blocking",true);build();checkUpdate(false);}
  int dp(int n) { return Math.round(n*getResources().getDisplayMetrics().density); }
  TextView tv(String s){TextView v=new TextView(this);v.setText(s);v.setTextSize(14);v.setGravity(Gravity.CENTER);v.setPadding(12,0,12,0);return v;}
  void build(){root=new FrameLayout(this);LinearLayout page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);
    LinearLayout top=new LinearLayout(this);top.setPadding(6,4,6,2);address=new EditText(this);address.setSingleLine();address.setHint("搜索或输入网址");address.setTextSize(15);top.addView(address,new LinearLayout.LayoutParams(0,dp(50),1));Button go=new Button(this);go.setText("前往");top.addView(go,new LinearLayout.LayoutParams(dp(70),dp(50)));page.addView(top);
    LinearLayout actions=new LinearLayout(this);String[] names={"‹","›","↻","标签","书签","设置"};for(String n:names){TextView x=tv(n);actions.addView(x,new LinearLayout.LayoutParams(0,dp(44),1));if(n.equals("‹"))x.setOnClickListener(v->{if(web.canGoBack())web.goBack();});if(n.equals("›"))x.setOnClickListener(v->{if(web.canGoForward())web.goForward();});if(n.equals("↻"))x.setOnClickListener(v->web.reload());if(n.equals("标签"))x.setOnClickListener(v->tabs());if(n.equals("书签"))x.setOnClickListener(v->bookmarks());if(n.equals("设置"))x.setOnClickListener(v->settings());}page.addView(actions);
    status=tv("auv  •  广告拦截开启");status.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);status.setTextColor(Color.DKGRAY);status.setText("auv  ·  " + BuildConfig.VERSION_NAME);page.addView(status,new LinearLayout.LayoutParams(-1,dp(24)));pages = new FrameLayout(this);
    page.addView(pages,new LinearLayout.LayoutParams(-1,0,1));root.addView(page);
    FloatingActionButton ai=new FloatingActionButton(this);ai.setImageResource(android.R.drawable.ic_dialog_info);ai.setContentDescription("auv AI");FrameLayout.LayoutParams ap=new FrameLayout.LayoutParams(dp(52),dp(52),Gravity.RIGHT|Gravity.BOTTOM);ap.setMargins(0,0,24,24);root.addView(ai,ap);ai.setOnClickListener(v->toggleAi());setContentView(root);go.setOnClickListener(v->load());address.setOnEditorActionListener((v,a,e)->{load();return true;});restoreTabs();}
  void load() {
    String input = address.getText().toString().trim();
    if (input.isEmpty()) return;
    if (input.matches("(?i)https?://.*")) web.loadUrl(input);
    else if (input.matches("[^\\s/]+\\.[^\\s]+")) web.loadUrl("https://" + input);
    else web.loadUrl("https://www.google.com/search?q=" + Uri.encode(input));
    ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
        .hideSoftInputFromWindow(address.getWindowToken(),0);
    web.requestFocus();
  }

  void restoreTabs() {
    int selected = prefs.getInt("selected",0);
    try {
      JSONArray saved = new JSONArray(prefs.getString("tabs", "[]"));
      for (int i = 0; i < saved.length() && i < 16; i++) newTab(saved.getString(i));
    } catch (JSONException ignored) { }
    if (openTabs.isEmpty()) newTab(home);
    else select(openTabs.get(Math.min(openTabs.size() - 1, selected)));
  }

  void saveTabs() {
    JSONArray saved = new JSONArray();
    for (WebView tab : openTabs) saved.put(tab.getUrl() != null ? tab.getUrl() : home);
    prefs.edit().putString("tabs", saved.toString()).putInt("selected", Math.max(0, openTabs.indexOf(web))).apply();
  }

  @Override protected void onPause() { saveTabs(); super.onPause(); }

  void select(WebView tab) {
    if (web != null) { web.onPause(); pages.removeView(web); }
    web = tab;
    web.onResume();
    pages.addView(tab,new FrameLayout.LayoutParams(-1,-1));
    address.setText(tab.getUrl());
  }

  void newTab(String destination) {
    if (openTabs.size() >= 16) { Toast.makeText(this,"最多打开 16 个标签",0).show(); return; }
    WebView tab = new WebView(this);
    WebSettings settings = tab.getSettings();
    settings.setJavaScriptEnabled(true);
    settings.setDomStorageEnabled(true);
    settings.setBuiltInZoomControls(true);
    settings.setDisplayZoomControls(false);
    settings.setAllowFileAccess(false);
    settings.setAllowContentAccess(false);
    CookieManager.getInstance().setAcceptThirdPartyCookies(tab,false);
    tab.setWebViewClient(new Client());
    tab.setWebChromeClient(new WebChromeClient() {
      @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
        if (fileChooser != null) fileChooser.onReceiveValue(null);
        fileChooser = callback;
        try { startActivityForResult(params.createIntent(), PICK_FILE); }
        catch (ActivityNotFoundException e) { fileChooser = null; return false; }
        return true;
      }
      @Override public void onShowCustomView(View view, CustomViewCallback callback) {
        if (fullscreen != null) { callback.onCustomViewHidden(); return; }
        fullscreen = view;
        fullCallback = callback;
        root.addView(view, new FrameLayout.LayoutParams(-1,-1));
      }
      @Override public void onHideCustomView() { closeFullscreen(); }
    });
    tab.setDownloadListener((u,ua,cd,m,l) -> new AlertDialog.Builder(this).setTitle("下载文件")
        .setMessage(URLUtil.guessFileName(u,cd,m)).setNegativeButton("取消",null)
        .setPositiveButton("下载",(d,w) -> download(u,ua,cd,m,null)).show());
    tab.setOnLongClickListener(v -> {
      WebView.HitTestResult hit = tab.getHitTestResult();
      String link = hit.getExtra();
      if (!http(link)) return false;
      new AlertDialog.Builder(this).setItems(new String[]{"在新标签打开","复制链接","分享链接"},(d,w) -> {
        if (w == 0) newTab(link);
        if (w == 1) ((ClipboardManager)getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("链接",link));
        if (w == 2) share(link);
      }).show();
      return true;
    });
    openTabs.add(tab);
    select(tab);
    tab.loadUrl(http(destination) ? destination : home);
  }

  WebChromeClient.CustomViewCallback fullCallback;
  void closeFullscreen() {
    if (fullscreen == null) return;
    root.removeView(fullscreen);
    fullscreen = null;
    WebChromeClient.CustomViewCallback done = fullCallback;
    fullCallback = null;
    done.onCustomViewHidden();
  }

  @Override protected void onActivityResult(int request,int result,Intent data) {
    super.onActivityResult(request,result,data);
    if (request == PICK_FILE && fileChooser != null) {
      fileChooser.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result,data));
      fileChooser = null;
    }
  }

  static boolean http(String u) {
    if (u == null) return false;
    String scheme = Uri.parse(u).getScheme();
    return "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
  }

  class Client extends WebViewClient {
    @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
      return !http(request.getUrl().toString());
    }
    @Override public void onPageFinished(WebView view,String u) {
      if (view == web && !address.hasFocus()) address.setText(u);
      if (http(u)) db.addHistory(view.getTitle(),u);
    }
    @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request) {
      if (!request.isForMainFrame() && blocking && adBlocker.block(request.getUrl().getHost())) {
        return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));
      }
      return null;
    }
  }

  void tabs() {
    String[] labels = new String[openTabs.size()];
    for (int i = 0; i < labels.length; i++) {
      WebView tab = openTabs.get(i);
      labels[i] = tab.getTitle() == null ? "加载中" : tab.getTitle();
    }
    new AlertDialog.Builder(this).setTitle("标签页")
        .setSingleChoiceItems(labels,openTabs.indexOf(web),(d,w) -> { select(openTabs.get(w)); d.dismiss(); })
        .setPositiveButton("新建",(d,w) -> newTab(home)).setNeutralButton("关闭当前",(d,w) -> closeTab())
        .setNegativeButton("返回",null).show();
  }

  void closeTab() {
    int index = openTabs.indexOf(web);
    WebView closing = web;
    openTabs.remove(index);
    pages.removeView(closing);
    web = null;
    closing.destroy();
    if (openTabs.isEmpty()) newTab(home);
    else select(openTabs.get(Math.min(index,openTabs.size()-1)));
  }

  @Override public void onBackPressed() {
    if (fullscreen != null) closeFullscreen();
    else if (aiPanel != null) toggleAi();
    else if (web.canGoBack()) web.goBack();
    else super.onBackPressed();
  }

  @Override protected void onDestroy() {
    pages.removeAllViews();
    for (WebView tab : openTabs) tab.destroy();
    network.shutdownNow();
    db.close();
    super.onDestroy();
  }

  void share(String link) {
    startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,link),"分享网页"));
  }

  volatile boolean blocking = true;
  void download(String url,String agent,String disposition,String mime,String updateName) {
    if (!http(url)) { Toast.makeText(this,"此链接无法交给系统下载",0).show(); return; }
    try {
      String name = updateName == null ? URLUtil.guessFileName(url,disposition,mime) : updateName;
      DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
      request.setTitle(name).setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
      if (mime != null) request.setMimeType(mime);
      if (agent != null) request.addRequestHeader("User-Agent",agent);
      request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS,name);
      ((DownloadManager)getSystemService(DOWNLOAD_SERVICE)).enqueue(request);
      Toast.makeText(this,"下载已开始，可在下载列表查看",0).show();
    } catch (RuntimeException e) { Toast.makeText(this,"无法开始下载",0).show(); }
  }

  void downloads() {
    DownloadManager manager = (DownloadManager)getSystemService(DOWNLOAD_SERVICE);
    ArrayList<Long> ids = new ArrayList<>();
    ArrayList<String> labels = new ArrayList<>();
    try (android.database.Cursor rows = manager.query(new DownloadManager.Query())) {
      while (rows != null && rows.moveToNext()) {
        long id = rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
        int state = rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
        String title = rows.getString(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE));
        ids.add(id);
        labels.add(title + (state == DownloadManager.STATUS_SUCCESSFUL ? " · 已完成" : state == DownloadManager.STATUS_FAILED ? " · 失败" : " · 等待或下载中"));
      }
    }
    AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("下载").setNegativeButton("返回",null);
    if (labels.isEmpty()) dialog.setMessage("暂无下载");
    else dialog.setItems(labels.toArray(new String[0]),(d,w) -> {
      long id = ids.get(w);
      Uri file = manager.getUriForDownloadedFile(id);
      new AlertDialog.Builder(this).setTitle(labels.get(w))
          .setPositiveButton("打开",(x,y) -> {
            if (file == null) return;
            try { startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(file,manager.getMimeTypeForDownloadedFile(id)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
            catch (ActivityNotFoundException e) { Toast.makeText(this,"没有可打开此文件的应用",0).show(); }
          }).setNeutralButton("移除",(x,y) -> new AlertDialog.Builder(this).setMessage("删除此下载记录及文件？")
              .setPositiveButton("删除",(a,b) -> manager.remove(id)).setNegativeButton("取消",null).show())
          .setNegativeButton("返回",null).show();
    });
    dialog.show();
  }

  void bookmarks() { library("书签","bookmarks"); }
  void history() { library("历史记录","history"); }
  void library(String title,String table) {
    ArrayList<String[]> items = db.list(table);
    String[] labels = new String[items.size()];
    for (int i=0;i<labels.length;i++) {
      String[] item=items.get(i);
      labels[i]=(item[0]==null || item[0].isEmpty() ? item[1] : item[0]+"\n"+item[1]);
    }
    AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(title).setNegativeButton("返回",null);
    if (labels.length == 0) dialog.setMessage("暂无记录");
    else dialog.setItems(labels,(d,w) -> web.loadUrl(items.get(w)[1]));
    if (table.equals("bookmarks")) dialog.setPositiveButton("收藏当前页",(d,w) -> {
      if (http(web.getUrl())) db.addBookmark(web.getTitle(),web.getUrl());
    });
    else dialog.setNeutralButton("清除",(d,w) -> new AlertDialog.Builder(this).setMessage("清除浏览历史？")
        .setPositiveButton("清除",(x,y) -> db.getWritableDatabase().delete("history",null,null)).setNegativeButton("取消",null).show());
    dialog.show();
  }

  void settings() {
    String[] names = {"AI 服务商","MCP 服务","历史记录","下载","页面内查找","分享网页",
        "桌面网站","广告拦截 · " + (blocking ? "开启" : "关闭"),"检查更新 · " + BuildConfig.VERSION_NAME};
    new AlertDialog.Builder(this).setTitle("auv 设置").setItems(names,(d,w) -> {
      switch (w) {
        case 0: provider(); break;
        case 1: mcp(); break;
        case 2: history(); break;
        case 3: downloads(); break;
        case 4:
          EditText query = new EditText(this);
          new AlertDialog.Builder(this).setTitle("页面内查找").setView(query)
              .setPositiveButton("查找",(x,y) -> { web.findAllAsync(query.getText().toString()); findControls(); })
              .setNegativeButton("取消",null).show();
          break;
        case 5: if (web.getUrl()!=null) share(web.getUrl()); break;
        case 6:
          WebSettings config=web.getSettings();
          boolean desktop=!config.getUseWideViewPort();
          config.setUseWideViewPort(desktop);
          config.setLoadWithOverviewMode(desktop);
          config.setUserAgentString(desktop ? config.getUserAgentString().replaceFirst("Android[^;)]*(; [^)]*)?","X11; Linux x86_64").replace(" Mobile","") : null);
          web.reload();
          break;
        case 7: blocking=!blocking; prefs.edit().putBoolean("blocking",blocking).apply(); web.reload(); break;
        case 8: checkUpdate(true); break;
      }
    }).setNegativeButton("返回",null).show();
  }

  void findControls() {
    WebView tab = web;
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle("页面内查找")
        .setNeutralButton("上一处",null).setPositiveButton("下一处",null).setNegativeButton("结束",null).create();
    dialog.setOnDismissListener(d -> tab.clearMatches());
    dialog.show();
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> tab.findNext(false));
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> tab.findNext(true));
  }

  LinearLayout form() {
    LinearLayout panel = new LinearLayout(this);
    panel.setOrientation(LinearLayout.VERTICAL);
    panel.setPadding(dp(18),dp(8),dp(18),dp(8));
    return panel;
  }

  EditText field(LinearLayout panel,String hint,String saved,boolean secret) {
    EditText input = new EditText(this);
    input.setHint(hint);
    input.setText(saved);
    input.setSingleLine();
    if (secret) input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
    panel.addView(input);
    return input;
  }

  interface Task<T> { T run() throws Exception; }
  interface Result<T> { void accept(T value); }
  final java.util.concurrent.ExecutorService network = java.util.concurrent.Executors.newFixedThreadPool(3);

  <T> java.util.concurrent.Future<?> request(Task<T> task,Result<T> success,Result<String> failure) {
    return network.submit(() -> {
      try {
        T result=task.run();
        runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) success.accept(result); });
      } catch (Exception e) {
        String message = e instanceof IOException ? e.getMessage() : "响应格式或服务配置有误";
        runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) failure.accept(message); });
      }
    });
  }

  void message(String text) { Toast.makeText(this,text,Toast.LENGTH_LONG).show(); }

  void serviceSettings(boolean mcp) {
    String prefix = mcp ? "mcp" : "ai";
    LinearLayout panel = form();
    EditText endpoint = field(panel,mcp ? "MCP HTTPS 端点" : "API Base URL（含 /v1）",
        prefs.getString(prefix+".url",mcp ? "" : "https://api.openai.com/v1"),false);
    EditText model = mcp ? null : field(panel,"模型",prefs.getString("ai.model","gpt-4o-mini"),false);
    String saved = "";
    try { saved = SecretStore.get(prefs,prefix+".token"); } catch (Exception ignored) { }
    EditText token = field(panel,mcp ? "Bearer Token（可选）" : "API Key（可选）",saved,true);
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle(mcp ? "MCP 服务" : "OpenAI 兼容服务")
        .setView(panel).setPositiveButton("保存",null).setNegativeButton("取消",null)
        .setNeutralButton(mcp ? "查看工具" : "清除对话",(d,w) -> {
          if (mcp) discoverTools(); else resetChat();
        }).create();
    dialog.show();
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
      String url=endpoint.getText().toString().trim();
      if (!ServiceClient.https(url)) { endpoint.setError("请输入有效的 HTTPS 地址"); return; }
      if (model != null && model.length()==0) { model.setError("请输入模型 ID"); return; }
      try {
        SharedPreferences.Editor change=prefs.edit().putString(prefix+".url",url);
        if (model != null) change.putString("ai.model",model.getText().toString().trim()).remove("key");
        SecretStore.put(change,prefix+".token",token.getText().toString().trim());
        change.apply();
        if (!mcp) resetChat();
        dialog.dismiss();
      } catch (Exception e) { message("无法安全保存凭据"); }
    });
  }

  void provider() { serviceSettings(false); }
  void mcp() { serviceSettings(true); }

  void discoverTools() {
    String url=prefs.getString("mcp.url","");
    if (url.isEmpty()) { message("请先保存 MCP 服务地址"); return; }
    message("正在连接 MCP…");
    request(() -> {
      ServiceClient.Mcp connection = new ServiceClient.Mcp(url,SecretStore.get(prefs,"mcp.token"));
      connection.connect();
      JSONArray tools=new JSONArray();
      String cursor=null;
      do {
        JSONObject params=new JSONObject();
        if (cursor!=null) params.put("cursor",cursor);
        JSONObject result=connection.call("tools/list",params);
        JSONArray batch=result.getJSONArray("tools");
        for (int i=0;i<batch.length() && tools.length()<200;i++) tools.put(batch.getJSONObject(i));
        String next=result.optString("nextCursor","");
        if (next.equals(cursor)) break;
        cursor=next.isEmpty()?null:next;
      } while (cursor!=null && tools.length()<200);
      return tools;
    }, tools -> showTools(url,tools),this::message);
  }

  void showTools(String url,JSONArray tools) {
    String[] names=new String[tools.length()];
    for (int i=0;i<names.length;i++) names[i]=tools.optJSONObject(i).optString("name");
    AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("MCP 工具").setNegativeButton("关闭",null);
    if (names.length==0) dialog.setMessage("服务没有提供工具");
    else dialog.setItems(names,(d,w) -> toolDetails(url,tools.optJSONObject(w)));
    dialog.show();
  }

  void toolDetails(String url,JSONObject tool) {
    LinearLayout panel=form();
    TextView details=new TextView(this);
    details.setText(tool.optString("description")+"\n\n"+tool.optString("inputSchema"));
    panel.addView(details);
    EditText args=new EditText(this);
    args.setHint("JSON 参数");
    args.setText("{}");
    panel.addView(args);
    ScrollView scroll=new ScrollView(this);
    scroll.addView(panel);
    new AlertDialog.Builder(this).setTitle(tool.optString("name")).setView(scroll).setNegativeButton("取消",null)
        .setPositiveButton("核对参数",(d,w) -> {
          try {
            JSONObject input=new JSONObject(args.getText().toString());
            String name=tool.getString("name");
            new AlertDialog.Builder(this).setTitle("执行 MCP 工具？").setMessage(url+"\n"+name+"\n\n"+input.toString(2))
                .setNegativeButton("取消",null).setPositiveButton("执行一次",(x,y) -> {
                  if (!url.equals(prefs.getString("mcp.url",""))) return;
                  request(() -> {
                    ServiceClient.Mcp connection=new ServiceClient.Mcp(url,SecretStore.get(prefs,"mcp.token"));
                    connection.connect();
                    return connection.call("tools/call",new JSONObject().put("name",name).put("arguments",input));
                  }, result -> new AlertDialog.Builder(this).setTitle("工具结果").setMessage(result.toString())
                      .setPositiveButton("关闭",null).show(),this::message);
                }).show();
          } catch (JSONException e) { message("参数必须是 JSON 对象"); }
        }).show();
  }

  JSONArray conversation=new JSONArray();
  String transcript="";
  java.util.concurrent.Future<?> chatRequest;
  int chatGeneration;
  float panelX=-1, panelY=-1;

  void resetChat() {
    conversation=new JSONArray();
    transcript="";
    if (aiPanel!=null) toggleAi();
  }

  void toggleAi() {
    if (aiPanel!=null) {
      chatGeneration++;
      if (chatRequest!=null) chatRequest.cancel(true);
      root.removeView(aiPanel);
      aiPanel=null;
      return;
    }
    aiPanel=form();
    android.graphics.drawable.GradientDrawable surface=new android.graphics.drawable.GradientDrawable();
    surface.setColor(0xfff7f5ff);
    surface.setCornerRadius(dp(22));
    aiPanel.setBackground(surface);
    aiPanel.setElevation(dp(12));
    LinearLayout panel=aiPanel;
    LinearLayout header=new LinearLayout(this);
    TextView title=tv("auv AI");
    title.setTextColor(0xff231a39);
    header.addView(title,new LinearLayout.LayoutParams(0,dp(46),1));
    Button close=new Button(this);
    close.setText("关闭");
    header.addView(close);
    close.setOnClickListener(v -> toggleAi());
    panel.addView(header);
    ScrollView scroll=new ScrollView(this);
    TextView output=new TextView(this);
    output.setTextColor(0xff231a39);
    output.setTextIsSelectable(true);
    output.setText(transcript);
    scroll.addView(output);
    panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
    CheckBox include=new CheckBox(this);
    include.setText("附上当前页正文");
    include.setTextColor(0xff231a39);
    panel.addView(include);
    EditText question=field(panel,"输入问题","",false);
    question.setTextColor(0xff231a39);
    question.setHintTextColor(0xff605770);
    Button send=new Button(this);
    send.setText("发送");
    panel.addView(send);
    int width=Math.min(dp(340),root.getWidth()-dp(20));
    int height=Math.min(dp(400),Math.max(dp(220),root.getHeight()*2/3));
    root.addView(panel,new FrameLayout.LayoutParams(width,height,Gravity.TOP|Gravity.LEFT));
    panel.setX(panelX<0?root.getWidth()-width-dp(10):Math.min(panelX,root.getWidth()-width));
    panel.setY(panelY<0?dp(92):Math.min(panelY,Math.max(0,root.getHeight()-height)));
    title.setOnTouchListener(new View.OnTouchListener() {
      float offsetX,offsetY;
      public boolean onTouch(View view,android.view.MotionEvent event) {
        if (event.getAction()==android.view.MotionEvent.ACTION_DOWN) {
          offsetX=event.getRawX()-panel.getX(); offsetY=event.getRawY()-panel.getY();
        } else if (event.getAction()==android.view.MotionEvent.ACTION_MOVE) {
          panelX=Math.max(0,Math.min(event.getRawX()-offsetX,root.getWidth()-panel.getWidth()));
          panelY=Math.max(0,Math.min(event.getRawY()-offsetY,root.getHeight()-panel.getHeight()));
          panel.setX(panelX); panel.setY(panelY);
        } else if (event.getAction()==android.view.MotionEvent.ACTION_UP) view.performClick();
        return true;
      }
    });
    send.setOnClickListener(v -> {
      String text=question.getText().toString().trim();
      if (text.isEmpty()) return;
      if (prefs.getString("ai.url","").isEmpty()) { provider(); return; }
      if (include.isChecked()) {
        WebView source=web;
        String pageUrl=source.getUrl();
        new AlertDialog.Builder(this).setTitle("发送网页正文？")
            .setMessage("当前页可见正文将发送至\n"+prefs.getString("ai.url", ""))
            .setNegativeButton("取消",null).setPositiveButton("发送",(d,w) -> {
              send.setEnabled(false);
              source.evaluateJavascript("(()=>{const n=document.querySelector('article,main')||document.body;return (n?.innerText||'').slice(0,12000)})()", raw -> {
                if (aiPanel!=panel) return;
                if (web!=source || !java.util.Objects.equals(pageUrl,source.getUrl())) { send.setEnabled(true); return; }
                String body="";
                try { body=String.valueOf(new JSONTokener(raw).nextValue()); } catch (Exception ignored) { }
                ask(text,text+"\n\n以下是供分析的网页正文：\n"+body,question,output,scroll,send);
              });
            }).show();
      } else ask(text,text,question,output,scroll,send);
    });
  }

  void ask(String visible,String prompt,EditText question,TextView output,ScrollView scroll,Button send) {
    int generation=++chatGeneration;
    send.setEnabled(false);
    question.setText("");
    output.setText(transcript+"你："+visible+"\n\n正在生成…");
    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    String url=prefs.getString("ai.url","");
    String model=prefs.getString("ai.model","");
    try {
      JSONArray turns=new JSONArray(conversation.toString());
      turns.put(new JSONObject().put("role","user").put("content",prompt));
      chatRequest=request(() -> ServiceClient.chat(url,SecretStore.get(prefs,"ai.token"),model,turns),response -> {
        if (chatGeneration!=generation) return;
        try {
          turns.put(new JSONObject().put("role","assistant").put("content",response));
          while(turns.length()>16) { turns.remove(0); turns.remove(0); }
          conversation=turns;
        } catch (JSONException ignored) { }
        transcript=(transcript+"你："+visible+"\n\nauv AI："+response+"\n\n");
        if (transcript.length()>32000) transcript=transcript.substring(transcript.length()-32000);
        output.setText(transcript);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        send.setEnabled(true);
      }, error -> {
        if (chatGeneration!=generation) return;
        output.setText(transcript+"请求失败："+error);
        question.setText(visible);
        send.setEnabled(true);
      });
    } catch (JSONException e) { send.setEnabled(true); }
  }

  void checkUpdate(boolean manual) {
    request(() -> ServiceClient.get("https://api.github.com/repos/jiaqing8090/auv-browser/releases/latest"), release -> {
      String tag=release.optString("tag_name");
      if (versionCode(tag)<=BuildConfig.VERSION_CODE) { if (manual) message("当前已是最新版本"); return; }
      JSONArray assets=release.optJSONArray("assets");
      String filename="auv-"+tag.substring(1)+".apk";
      String expected="https://github.com/jiaqing8090/auv-browser/releases/download/"+tag+"/"+filename;
      for (int i=0;assets!=null && i<assets.length();i++) {
        JSONObject asset=assets.optJSONObject(i);
        if (asset==null || !expected.equals(asset.optString("browser_download_url"))) continue;
        status.setText("auv  ·  " + tag + " 可更新");
        status.setOnClickListener(v -> checkUpdate(true));
        if (manual) new AlertDialog.Builder(this).setTitle("更新到 " + tag)
            .setMessage("下载完成后，在下载列表打开 APK，由 Android 安装器确认更新。")
            .setNegativeButton("取消",null).setPositiveButton("下载",(d,w) -> download(expected,null,null,"application/vnd.android.package-archive",filename)).show();
        return;
      }
      if (manual) message("发现新版本，APK 尚未发布");
    },error -> { if (manual) message("检查更新失败："+error); });
  }

  static int versionCode(String tag) {
    if (!tag.matches("v[0-9]{1,4}\\.[0-9]{1,2}\\.[0-9]{1,2}")) return -1;
    String[] parts=tag.substring(1).split("\\.");
    return Integer.parseInt(parts[0])*10000+Integer.parseInt(parts[1])*100+Integer.parseInt(parts[2]);
  }
}
