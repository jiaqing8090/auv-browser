package com.auv.browser;

import android.app.*;import android.os.*;import android.content.*;import android.app.DownloadManager;import android.graphics.Color;import android.net.Uri;import android.view.*;import android.webkit.*;import android.widget.*;import android.text.InputType;import com.google.android.material.floatingactionbutton.FloatingActionButton;import java.io.*;import java.net.HttpURLConnection;import java.net.URI;import java.util.*;import org.json.*;

public class MainActivity extends Activity {
  FrameLayout root; WebView web; EditText address; TextView status; BrowserDb db; AdBlocker adBlocker; LinearLayout aiPanel; SharedPreferences prefs; AgentPanel agentPanel;
  FrameLayout pages;
  final ArrayList<WebView> openTabs = new ArrayList<>();
  static final int PICK_FILE = 31;
  static final int PICK_SANDBOX_FILE = 32;
  static final int PICK_SANDBOX_SAVE = 33;
  String pendingSandboxArtifact;
  ValueCallback<Uri[]> fileChooser;
  View fullscreen;
  private static final String HOME = "about:blank";
  private static final String SEARCH = "https://www.baidu.com/s?wd=";
  private ToolbarIcon tabButton;
  private Button aiButton;
  private FrameLayout startPage;
  private EditText homeSearch;
  private ProgressBar progress;
  private View statusSurface;
  private LinearLayout top;
  private ToolbarIcon searchIcon, goIcon;
  private int themeRequest;
  private TextView mcpStatus;
  private TextView mcpInlineStatus;
  private int mcpCheck;
  private String mcpError;
  private final int ink = 0xff182a27;
  private final int accent = 0xff235e51;
  private final ArrayList<String> sniffedResources = new ArrayList<>();

  @Override public void onCreate(Bundle state) {
    super.onCreate(state);
    db = new BrowserDb(this);
    adBlocker = new AdBlocker(this);
    prefs = getSharedPreferences("settings", MODE_PRIVATE);
    Cloud.purgeLegacyBase(this);
    blocking = prefs.getBoolean("blocking",true);
    build();
    askLegacyStorage();
    checkMcp(false);
    checkUpdate(false);
    Cloud.syncNow(this);
  }

  /** Android 9 及以下写相册要运行时权限；10 以后走 MediaStore 不需要。 */
  private void askLegacyStorage() {
    if (Build.VERSION.SDK_INT < 23 || Build.VERSION.SDK_INT >= 29) return;
    if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
    requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4211);
  }

  int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

  TextView tv(String text) {
    TextView view = new TextView(this);
    view.setText(text);
    view.setTextSize(14);
    view.setGravity(Gravity.CENTER);
    return view;
  }

  android.graphics.drawable.GradientDrawable rounded(int color, int radius) {
    android.graphics.drawable.GradientDrawable shape = new android.graphics.drawable.GradientDrawable();
    shape.setColor(color);
    shape.setCornerRadius(dp(radius));
    return shape;
  }

  Button control(String text,String label,Runnable action) {
    Button button = new Button(this,null,android.R.attr.borderlessButtonStyle);
    button.setText(text);
    button.setTextColor(ink);
    button.setTextSize(14);
    button.setMinWidth(0);
    button.setMinimumWidth(0);
    button.setPadding(0,0,0,0);
    button.setContentDescription(label);
    button.setOnClickListener(v -> action.run());
    return button;
  }

  void build() {
    FrameLayout window = new FrameLayout(this);
    window.setBackgroundColor(0xfffcfdfb);
    statusSurface = new View(this);
    window.setClipToPadding(false);
    window.addView(statusSurface,new FrameLayout.LayoutParams(-1,0));
    androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(),false);
    getWindow().setStatusBarColor(Color.TRANSPARENT);
    androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window,(view,insets) -> {
      androidx.core.graphics.Insets edges = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
          | androidx.core.view.WindowInsetsCompat.Type.displayCutout() | androidx.core.view.WindowInsetsCompat.Type.ime());
      view.setPadding(edges.left,edges.top,edges.right,edges.bottom);
      ViewGroup.LayoutParams surface = statusSurface.getLayoutParams();
      if (surface.height != edges.top) {
        surface.height = edges.top;
        statusSurface.setLayoutParams(surface);
      }
      statusSurface.setTranslationY(-edges.top);
      return insets;
    });
    root = new FrameLayout(this);
    window.addView(root,new FrameLayout.LayoutParams(-1,-1));
    LinearLayout page = new LinearLayout(this);
    page.setOrientation(LinearLayout.VERTICAL);
    page.setBackgroundColor(0xfffcfdfb);
    top = new LinearLayout(this);
    top.setPadding(dp(12),dp(6),dp(10),0);
    top.setGravity(Gravity.CENTER_VERTICAL);
    address = new EditText(this);
    address.setSingleLine();
    address.setTextSize(15);
    address.setTextColor(ink);
    address.setHintTextColor(0xff526660);
    address.setHint("搜索或输入网址");
    address.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
    address.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
    address.setPadding(dp(16),0,dp(12),0);
    address.setBackground(rounded(0xffedf3ef,20));
    searchIcon = icon("search","搜索或输入网址",() -> focusSearch(address));
    goIcon = icon("go","前往",this::load);
    top.addView(searchIcon,new LinearLayout.LayoutParams(dp(40),dp(48)));
    top.addView(address,new LinearLayout.LayoutParams(0,dp(44),1));
    top.addView(goIcon,new LinearLayout.LayoutParams(dp(54),dp(48)));
    page.addView(top);

    status = tv("");
    status.setVisibility(View.GONE);
    status.setTextColor(0xff55536e);
    status.setTextSize(12);
    page.addView(status,new LinearLayout.LayoutParams(-1,dp(23)));
    progress = new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
    progress.setMax(100);
    progress.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
    progress.setVisibility(View.INVISIBLE);
    page.addView(progress,new LinearLayout.LayoutParams(-1,dp(2)));
    pages = new FrameLayout(this);
    page.addView(pages,new LinearLayout.LayoutParams(-1,0,1));

    LinearLayout bar = new LinearLayout(this);
    bar.setPadding(dp(4),0,dp(4),0);
    ToolbarIcon[] buttons = {
        icon("back","后退",() -> { if(web.canGoBack()) web.goBack(); }),
        icon("forward","前进",() -> { if(web.canGoForward()) web.goForward(); }),
        icon("home","主页",() -> showHome(web)),
        icon("tabs","标签页",this::tabs),
        icon("menu","菜单",this::browserMenu)
    };
    tabButton = buttons[3];
    for (ToolbarIcon button : buttons) bar.addView(button,new LinearLayout.LayoutParams(0,dp(52),1));
    page.addView(bar);
    mcpStatus = tv("");
    mcpStatus.setTextSize(12);
    mcpStatus.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    mcpStatus.setPadding(dp(14),0,dp(14),0);
    mcpStatus.setOnClickListener(v -> {
      String details = mcpError;
      new AlertDialog.Builder(this).setTitle(mcpStatus.getText()).setMessage(details)
          .setNeutralButton("MCP 设置",(d,w) -> mcpServers())
          .setPositiveButton("重新连接",(d,w) -> checkMcp(true))
          .setNegativeButton("关闭",null).show();
    });
    // MCP status is shown inside the MCP settings dialog, not on the home page.
    mcpStatus.setVisibility(View.GONE);
    root.addView(page,new FrameLayout.LayoutParams(-1,-1));
    Button ai = control("AI","auv AI",this::toggleAi);
    aiButton = ai;
    ai.setVisibility(prefs.getBoolean("ai.button",true) ? View.VISIBLE : View.GONE);
    ai.setTextColor(0xffffffff);
    ai.setBackground(rounded(accent,26));
    ai.setElevation(dp(4));
    final FrameLayout.LayoutParams floating = new FrameLayout.LayoutParams(dp(52),dp(52),Gravity.LEFT|Gravity.TOP);
    int screenW = getResources().getDisplayMetrics().widthPixels;
    int screenH = getResources().getDisplayMetrics().heightPixels;
    floating.leftMargin = prefs.getInt("ai.x", screenW - dp(68));
    floating.topMargin = prefs.getInt("ai.y", screenH - dp(140));
    root.addView(ai,floating);
    ai.setOnTouchListener(new View.OnTouchListener() {
      private float downRawX;
      private float downRawY;
      private int startLeft;
      private int startTop;
      private boolean moved;

      @Override public boolean onTouch(View v,android.view.MotionEvent event) {
        switch (event.getActionMasked()) {
          case android.view.MotionEvent.ACTION_DOWN:
            downRawX = event.getRawX();
            downRawY = event.getRawY();
            startLeft = floating.leftMargin;
            startTop = floating.topMargin;
            moved = false;
            v.setAlpha(0.75f);
            return true;
          case android.view.MotionEvent.ACTION_MOVE: {
            int dx = (int) (event.getRawX() - downRawX);
            int dy = (int) (event.getRawY() - downRawY);
            if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
            int maxX = Math.max(0,root.getWidth() - v.getWidth());
            int maxY = Math.max(0,root.getHeight() - v.getHeight());
            floating.leftMargin = Math.max(0,Math.min(maxX,startLeft + dx));
            floating.topMargin = Math.max(0,Math.min(maxY,startTop + dy));
            v.setLayoutParams(floating);
            return true;
          }
          case android.view.MotionEvent.ACTION_UP:
          case android.view.MotionEvent.ACTION_CANCEL:
            v.setAlpha(1f);
            if (!moved) {
              toggleAi();
            } else {
              prefs.edit().putInt("ai.x",floating.leftMargin).putInt("ai.y",floating.topMargin).apply();
            }
            return true;
          default:
            return false;
        }
      }
    });
    setContentView(window);
    address.setOnEditorActionListener((v,action,event) -> {
      if (action != android.view.inputmethod.EditorInfo.IME_ACTION_GO) return false;
      load();
      return true;
    });
    buildStartPage();
    restoreTabs();
    pages.setFocusableInTouchMode(true);
    pages.requestFocus();
  }

  ToolbarIcon icon(String type, String label, Runnable action) {
    return new ToolbarIcon(this, type, label, ink, action);
  }

  void focusSearch(EditText field) {
    field.requestFocus();
    ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
        .showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
  }

  void buildStartPage() {
    startPage = new FrameLayout(this);
    startPage.setBackgroundColor(0xfffcfdfb);
    startPage.setClickable(true);
    LinearLayout group = new LinearLayout(this);
    group.setOrientation(LinearLayout.VERTICAL);
    group.setGravity(Gravity.CENTER_HORIZONTAL);
    group.setPadding(dp(24),0,dp(24),0);
    TextView wordmark = tv("auv");
    wordmark.setTextColor(accent);
    wordmark.setTextSize(72);
    wordmark.setTypeface(android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.NORMAL));
    wordmark.setLetterSpacing(-0.07f);
    group.addView(wordmark,new LinearLayout.LayoutParams(-1,dp(96)));

    LinearLayout searchBox = new LinearLayout(this);
    searchBox.setGravity(Gravity.CENTER_VERTICAL);
    android.graphics.drawable.GradientDrawable outline = rounded(0xffffffff,28);
    outline.setStroke(dp(1),0xffafc3b9);
    searchBox.setBackground(outline);
    homeSearch = new EditText(this);
    homeSearch.setSingleLine();
    homeSearch.setHint("搜索或输入网址");
    homeSearch.setTextSize(15);
    homeSearch.setTextColor(ink);
    homeSearch.setHintTextColor(0xff526660);
    homeSearch.setBackground(null);
    homeSearch.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
    homeSearch.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
    searchBox.addView(icon("search","搜索",() -> focusSearch(homeSearch)),new LinearLayout.LayoutParams(dp(48),dp(52)));
    searchBox.addView(homeSearch,new LinearLayout.LayoutParams(0,dp(52),1));
    searchBox.addView(icon("go","打开搜索结果",() -> loadFrom(homeSearch)),new LinearLayout.LayoutParams(dp(48),dp(52)));
    LinearLayout.LayoutParams searchSize = new LinearLayout.LayoutParams(-1,dp(54));
    searchSize.topMargin = dp(12);
    group.addView(searchBox,searchSize);
    startPage.addView(group,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));
    startPage.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
      group.setTranslationY(-Math.max(0,(b-t-dp(205))*0.12f));
      int width = Math.min(r-l,dp(520));
      if (width>0 && group.getLayoutParams().width!=width) {
        FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams)group.getLayoutParams();
        layout.width=width;
        group.setLayoutParams(layout);
      }
    });
    homeSearch.setOnEditorActionListener((v,action,event) -> {
      if (action != android.view.inputmethod.EditorInfo.IME_ACTION_GO) return false;
      loadFrom(homeSearch);
      return true;
    });
    pages.addView(startPage,new FrameLayout.LayoutParams(-1,-1));
  }

  void showHome(WebView target) {
    target.loadUrl(HOME);
    if (target==web) {
      themeRequest++;
      applyPageColor(0xfffcfdfb);
      showStartPage(true);
    }
  }

  void showStartPage(boolean show) {
    startPage.setVisibility(show ? View.VISIBLE : View.GONE);
    if (show) {
      startPage.bringToFront();
      if (!address.hasFocus()) address.setText("");
    }
  }

  void browserMenu() {
    String[] options={"刷新网页","书签","历史记录","下载","扫描二维码","资源嗅探","隐身模式","auv AI","设置","开发者工具","关于我们","赞助我们"};
    new AlertDialog.Builder(this).setTitle("auv").setItems(options,(d,i) -> {
      switch(i) {
        case 0: web.reload(); break;
        case 1: bookmarks(); break;
        case 2: history(); break;
        case 3: downloads(); break;
        case 4: scanQr(); break;
        case 5: sniffResources(); break;
        case 6: toggleIncognito(); break;
        case 7: toggleAi(); break;
        case 8: settings(); break;
        case 9: developerTools(); break;
        case 10: aboutUs(); break;
        case 11: sponsorUs(); break;
      }
    }).setNegativeButton("关闭",null).show();
  }

  void aboutUs() {
    request(() -> Cloud.publicInfo(this), info -> {
      String text = info.optString("about", "").trim();
      if (text.isEmpty()) text = "auv 浏览器\n\n简洁、可扩展的 Android 浏览器。";
      new AlertDialog.Builder(this).setTitle("关于我们")
          .setMessage(text + "\n\n当前版本 " + BuildConfig.VERSION_NAME)
          .setPositiveButton("关闭", null).show();
    }, error -> message("获取关于信息失败：" + error));
  }

  void sponsorUs() {
    request(() -> Cloud.publicInfo(this), this::showSponsor, error -> message("获取赞助信息失败：" + error));
  }

  void showSponsor(JSONObject info) {
    String qr = publicLink(info.optString("sponsor_qr_url", ""));
    String link = publicLink(info.optString("sponsor_url", ""));
    LinearLayout panel = form();
    TextView tip = tv("感谢你支持 auv 的持续开发");
    tip.setTextSize(16); tip.setGravity(Gravity.CENTER); tip.setPadding(0,dp(8),0,dp(12));
    panel.addView(tip);
    ImageView image = new ImageView(this);
    image.setAdjustViewBounds(true); image.setScaleType(ImageView.ScaleType.FIT_CENTER);
    panel.addView(image,new LinearLayout.LayoutParams(-1,dp(300)));
    AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("赞助我们").setView(panel)
        .setNegativeButton("关闭", null);
    if (!link.isEmpty()) dialog.setPositiveButton("打开赞助链接",(d,w) -> {
      try { openExternalLink(link); }
      catch (Exception e) { message("无法打开赞助链接"); }
    });
    dialog.show();
    if (qr.isEmpty()) {
      image.setVisibility(View.GONE); tip.setText("后台还没有设置赞助二维码");
      return;
    }
    request(() -> downloadImage(qr), bitmap -> {
      if (bitmap == null) { image.setVisibility(View.GONE); tip.setText("赞助二维码加载失败"); }
      else image.setImageBitmap(bitmap);
    }, error -> { image.setVisibility(View.GONE); tip.setText("赞助二维码加载失败：" + error); });
  }

  String publicLink(String value) {
    String url = value == null ? "" : value.trim();
    if (url.startsWith("/") && !url.startsWith("//")) return Cloud.base(this) + url;
    return url.startsWith("https://") || url.startsWith("http://") ? url : "";
  }

  android.graphics.Bitmap downloadImage(String url) throws Exception {
    HttpURLConnection c = (HttpURLConnection)URI.create(url).toURL().openConnection();
    c.setConnectTimeout(10000); c.setReadTimeout(15000); c.setInstanceFollowRedirects(true);
    c.setRequestProperty("User-Agent","auv-android/" + android.os.Build.VERSION.SDK_INT);
    try {
      if (c.getResponseCode() >= 400) throw new IOException("HTTP " + c.getResponseCode());
      int size = c.getContentLength();
      if (size > 5 * 1024 * 1024) throw new IOException("二维码图片过大");
      try (InputStream in = c.getInputStream()) { return android.graphics.BitmapFactory.decodeStream(in); }
    } finally { c.disconnect(); }
  }

  void load() { loadFrom(address); }

  void loadFrom(EditText field) {
    String input = field.getText().toString().trim();
    if (input.isEmpty()) return;
    ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE))
        .hideSoftInputFromWindow(field.getWindowToken(),0);
    field.clearFocus();
    pages.requestFocus();
    if (field == homeSearch) field.setText("");
    showStartPage(false);
    if (input.matches("(?i)https?://.*")) web.loadUrl(input);
    else if (input.matches("[^\\s/]+\\.[^\\s]+")) web.loadUrl("https://" + input);
    else web.loadUrl(SEARCH + Uri.encode(input));
  }

  void restoreTabs() {
    int selected = prefs.getInt("selected",0);
    try {
      JSONArray saved = new JSONArray(prefs.getString("tabs", "[]"));
      for (int i = 0; i < saved.length() && i < 16; i++) newTab(saved.getString(i));
    } catch (JSONException ignored) { }
    if (openTabs.isEmpty()) newTab(HOME);
    else select(openTabs.get(Math.min(openTabs.size() - 1, selected)));
  }

  void saveTabs() {
    JSONArray saved = new JSONArray();
    for (WebView tab : openTabs) saved.put(tab.getUrl() != null ? tab.getUrl() : HOME);
    prefs.edit().putString("tabs", saved.toString()).putInt("selected", Math.max(0, openTabs.indexOf(web))).apply();
  }

  @Override protected void onPause() { saveTabs(); super.onPause(); }

  void select(WebView tab) {
    if (web != null) { web.onPause(); pages.removeView(web); }
    web = tab;
    web.onResume();
    pages.addView(tab,new FrameLayout.LayoutParams(-1,-1));
    String url = tab.getUrl();
    address.setText(http(url) ? url : "");
    tabButton.setCount(openTabs.size());
    showStartPage(url==null || HOME.equals(url));
    applyPageColor(0xfffcfdfb);
    if (http(url)) readPageColor(tab,url);
    progress.setProgress(tab.getProgress());
    progress.setVisibility(tab.getProgress() < 100 ? View.VISIBLE : View.INVISIBLE);
  }

  void newTab(String destination) { newTab(destination,true); }

  void newTab(String destination,boolean foreground) {
    if (openTabs.size() >= 16) { Toast.makeText(this,"最多打开 16 个标签",0).show(); return; }
    WebView tab = new WebView(this);
    WebSettings settings = tab.getSettings();
    settings.setJavaScriptEnabled(true);
    settings.setDomStorageEnabled(true);
    settings.setBuiltInZoomControls(true);
    settings.setDisplayZoomControls(false);
    settings.setAllowFileAccess(false);
    settings.setAllowContentAccess(false);
    configureDesktop(tab,prefs.getBoolean("desktop",false));
    if (incognito) { settings.setCacheMode(WebSettings.LOAD_NO_CACHE); settings.setDomStorageEnabled(false); }
    CookieManager.getInstance().setAcceptThirdPartyCookies(tab,false);
    tab.setWebViewClient(new Client());
    tab.setWebChromeClient(new WebChromeClient() {
      @Override public void onProgressChanged(WebView view,int value) {
        if (view == web) {
          progress.setProgress(value);
          progress.setVisibility(value < 100 ? View.VISIBLE : View.INVISIBLE);
        }
      }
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
    if (foreground || web == null) select(tab);
    else tabButton.setCount(openTabs.size());
    if (http(destination)) tab.loadUrl(destination);
    else showHome(tab);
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

  static boolean http(String u) {
    if (u == null) return false;
    String scheme = Uri.parse(u).getScheme();
    return "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
  }

  class Client extends WebViewClient {
    @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
      return !http(request.getUrl().toString());
    }
    @Override public void onPageStarted(WebView view,String url,android.graphics.Bitmap favicon) {
      if (view==web) {
        themeRequest++;
        applyPageColor(0xfffcfdfb);
        showStartPage(HOME.equals(url));
      }
    }
    @Override public void onPageFinished(WebView view,String u) {
      if (view == web && !address.hasFocus()) address.setText(http(u) ? u : "");
      if (http(u)) {
        if (prefs.getBoolean("desktop",false) && u.equals(view.getUrl())) {
          view.evaluateJavascript("(() => { const head = document.head; if (!head) return; "
              + "let viewport = head.querySelector('meta[name=viewport i]'); "
              + "if (!viewport) { viewport = document.createElement('meta'); viewport.name = 'viewport'; head.appendChild(viewport); } "
              + "viewport.content = 'width=980'; })()",null);
        }
        if (!incognito) db.addHistory(view.getTitle(),u);
        if (view == web) {
          readPageColor(view,u);
          int initial = themeRequest;
          view.postDelayed(() -> {
            if (initial == themeRequest && !isDestroyed()) readPageColor(view,u);
          },750);
        }
      }
    }
    @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request) {
      if (!request.isForMainFrame() && blocking && adBlocker.block(request.getUrl().getHost())) {
        return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));
      }
      if (!request.isForMainFrame() && http(request.getUrl().toString())) {
        String resource=request.getUrl().toString();
        synchronized(sniffedResources){ if(!sniffedResources.contains(resource)){sniffedResources.add(0,resource); if(sniffedResources.size()>200)sniffedResources.remove(sniffedResources.size()-1);} }
      }
      return null;
    }
  }

  void scanQr() { startActivityForResult(new Intent(this,ScanActivity.class),42); }
  @Override protected void onActivityResult(int request,int result,Intent data) {
    super.onActivityResult(request,result,data);
    if(request==42 && result==RESULT_OK && data!=null){String scanned=data.getStringExtra("scan_result");if(scanned!=null){String target=scanned.trim();if(target.matches("(?i)^https?://.*"))web.loadUrl(target);else if(target.matches("(?i)^[a-z][a-z0-9+.-]*:.*"))message(target);else web.loadUrl(SEARCH+Uri.encode(target));}return;}
    if(request==PICK_FILE && fileChooser!=null){fileChooser.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result,data));fileChooser=null;return;}
    if(request==PICK_SANDBOX_FILE && result==RESULT_OK && data!=null && data.getData()!=null && agentPanel!=null) agentPanel.addSandboxFile(data.getData());
    if(request==PICK_SANDBOX_SAVE && result==RESULT_OK && data!=null && data.getData()!=null && pendingSandboxArtifact!=null) {
      String source=pendingSandboxArtifact; pendingSandboxArtifact=null;
      try (InputStream in=new FileInputStream(source); OutputStream out=getContentResolver().openOutputStream(data.getData())) {
        if(out==null) throw new IOException("无法写入目标文件");
        byte[] buf=new byte[8192];int n;while((n=in.read(buf))>=0)out.write(buf,0,n);
        message("产物已保存");
      } catch(Exception e) { message("保存失败："+e.getMessage()); }
    }
  }
  void pickSandboxFile() {
    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    intent.setType("*/*");
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    startActivityForResult(intent,PICK_SANDBOX_FILE);
  }
  void sniffResources() {
    ArrayList<String> items; synchronized(sniffedResources){items=new ArrayList<>(sniffedResources);}
    if(items.isEmpty()){message("当前页面还没有发现资源");return;}
    String[] labels=new String[items.size()]; for(int i=0;i<labels.length;i++)labels[i]=items.get(i);
    new AlertDialog.Builder(this).setTitle("资源嗅探（"+labels.length+"）").setItems(labels,(d,w)->new AlertDialog.Builder(this).setTitle("资源操作").setItems(new String[]{"打开","复制链接","下载"},(x,a)->{String u=items.get(w);if(a==0)web.loadUrl(u);else if(a==1)((ClipboardManager)getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("资源链接",u));else download(u,null,null,java.net.URLConnection.guessContentTypeFromName(u),null);}).show()).setNegativeButton("关闭",null).show();
  }
  void toggleIncognito() {
    incognito=!incognito; Toast.makeText(this,incognito?"隐身模式已开启":"隐身模式已关闭",0).show();
    if(incognito) { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); }
    else { for(WebView tab:openTabs) tab.clearCache(true); }
  }

  void tabs() {
    String[] labels = new String[openTabs.size()];
    for (int i = 0; i < labels.length; i++) {
      WebView tab = openTabs.get(i);
      labels[i] = HOME.equals(tab.getUrl()) ? "主页" : tab.getTitle() == null ? "加载中" : tab.getTitle();
    }
    new AlertDialog.Builder(this).setTitle("标签页")
        .setSingleChoiceItems(labels,openTabs.indexOf(web),(d,w) -> { select(openTabs.get(w)); d.dismiss(); })
        .setPositiveButton("新建",(d,w) -> newTab(HOME)).setNeutralButton("关闭当前",(d,w) -> closeTab())
        .setNegativeButton("返回",null).show();
  }

  void closeTab() {
    int index = openTabs.indexOf(web);
    WebView closing = web;
    openTabs.remove(index);
    pages.removeView(closing);
    web = null;
    closing.destroy();
    if (openTabs.isEmpty()) newTab(HOME);
    else select(openTabs.get(Math.min(index,openTabs.size()-1)));
  }

  @Override public void onBackPressed() {
    if (fullscreen != null) closeFullscreen();
    else if (agentPanel != null && agentPanel.isShowing()) toggleAi();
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

  void openExternalLink(String link) {
    Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(link));
    startActivity(Intent.createChooser(view, "选择打开应用"));
  }

  void openWithChooser(Uri uri, String mime, String title) {
    Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    android.content.pm.PackageManager pm = getPackageManager();
    ArrayList<Intent> targets = new ArrayList<>();
    for (android.content.pm.ResolveInfo info : pm.queryIntentActivities(view, 0)) {
      if (info.activityInfo == null) continue;
      Intent target = new Intent(view).setPackage(info.activityInfo.packageName)
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
      targets.add(target);
    }
    if (targets.isEmpty()) throw new ActivityNotFoundException("没有兼容的外部应用");
    Intent chooser = Intent.createChooser(targets.remove(0), title);
    if (!targets.isEmpty()) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, targets.toArray(new Intent[0]));
    startActivity(chooser);
  }

  volatile boolean blocking = true;
  volatile boolean incognito = false;
  void download(String url,String agent,String disposition,String mime,String updateName) {
    if (!http(url)) { Toast.makeText(this,"此链接无法交给系统下载",0).show(); return; }
    try {
      String name = updateName == null ? URLUtil.guessFileName(url,disposition,mime) : updateName;
      DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
      request.setTitle(name).setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
      if (mime != null) request.setMimeType(mime);
      if (agent != null) request.addRequestHeader("User-Agent",agent);
      request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,name);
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
    AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("下载")
        .setNeutralButton("打开下载目录",(d,w) -> openDownloadFolder())
        .setNegativeButton("返回",null);
    if (labels.isEmpty()) dialog.setMessage("暂无下载");
    else dialog.setItems(labels.toArray(new String[0]),(d,w) -> {
      long id = ids.get(w);
      Uri file = manager.getUriForDownloadedFile(id);
      String mime = manager.getMimeTypeForDownloadedFile(id);
      if (mime == null || mime.isEmpty()) mime = "*/*";
      final String shareMime = mime;
      new AlertDialog.Builder(this).setTitle(labels.get(w))
          .setPositiveButton("打开",(x,y) -> {
            if (file == null) { message("文件还没下载完"); return; }
            try { openWithChooser(file, shareMime, "用其他应用打开"); }
            catch (ActivityNotFoundException e) { message("没有可打开此文件的应用"); }
          })
          .setNeutralButton("分享",(x,y) -> {
            if (file == null) { message("文件还没下载完"); return; }
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType(shareMime);
            share.putExtra(Intent.EXTRA_STREAM,file);
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { startActivity(Intent.createChooser(share,"分享文件")); }
            catch (Exception e) { message("没有可分享的应用"); }
          })
          .setNegativeButton("移除",(x,y) -> new AlertDialog.Builder(this).setMessage("删除此下载记录及文件？")
              .setPositiveButton("删除",(a,b) -> manager.remove(id)).setNegativeButton("取消",null).show())
          .show();
    });
    dialog.show();
  }

  /** 先把 Download 目录交给能处理目录 URI 的应用，再回退系统目录选择器。 */
  void openSystemDownloadFolder() {
    Uri downloads = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload");
    try {
      openWithChooser(downloads, "vnd.android.document/directory", "用文件管理器打开下载目录");
      return;
    } catch (Exception ignored) {}
    try {
      Intent tree = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
          .putExtra("android.provider.extra.INITIAL_URI", downloads)
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
      startActivity(tree);
    } catch (Exception e) {
      message("无法打开下载目录，请从系统文件管理器进入 Download 文件夹");
    }
  }

  void openDownloadFolder() {
    File directory = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath());
    if (!directory.isDirectory() || !directory.canRead()) {
      directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
    }
    if (directory == null || !directory.isDirectory()) {
      openSystemDownloadFolder();
      return;
    }
    File[] files = directory.listFiles(File::isFile);
    if (files == null) {
      openSystemDownloadFolder();
      return;
    }
    Arrays.sort(files, (left,right) -> left.getName().compareToIgnoreCase(right.getName()));
    String[] names = new String[files.length];
    for (int i = 0; i < files.length; i++) names[i] = files[i].getName();
    AlertDialog.Builder folder = new AlertDialog.Builder(this).setTitle("下载目录")
        .setNegativeButton("关闭",null);
    folder.setNeutralButton("用文件管理器打开",(d,w) -> openSystemDownloadFolder());
    if (names.length == 0) folder.setMessage("文件夹为空\n" + directory.getAbsolutePath());
    else folder.setItems(names,(d,w) -> {
      File file = files[w];
      if (!file.isFile()) { message("文件已移除"); return; }
      try {
        Uri uri = androidx.core.content.FileProvider.getUriForFile(this,getPackageName()+".downloads",file);
        startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,getContentResolver().getType(uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
      } catch (ActivityNotFoundException e) { message("没有可打开此文件的应用"); }
      catch (IllegalArgumentException | SecurityException e) { message("无法打开此文件"); }
    });
    folder.show();
  }

  void bookmarks() { new BookmarkPage(this).show(); }

  void history() {
    final ArrayList<BrowserDb.History> all = db.history();
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(16),dp(4),dp(16),0);
    EditText search = new EditText(this); search.setSingleLine(); search.setHint("搜索历史记录");
    box.addView(search,new LinearLayout.LayoutParams(-1,dp(50)));
    ListView list = new ListView(this); box.addView(list,new LinearLayout.LayoutParams(-1,dp(360)));
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle("历史记录").setView(box).setNeutralButton("清除全部",null).setNegativeButton("返回",null).create();
    ArrayList<BrowserDb.History> filtered = new ArrayList<>();
    Runnable refresh = () -> {
      filtered.clear();
      String q=search.getText().toString().trim().toLowerCase(Locale.ROOT); ArrayList<String> labels=new ArrayList<>(); String day="";
      java.text.SimpleDateFormat date=new java.text.SimpleDateFormat("yyyy年M月d日",Locale.CHINA); java.text.SimpleDateFormat time=new java.text.SimpleDateFormat("HH:mm",Locale.CHINA);
      for(BrowserDb.History h:all){ String title=h.title==null?"":h.title, url=h.url==null?"":h.url; if(!q.isEmpty() && !(title+" "+url).toLowerCase(Locale.ROOT).contains(q)) continue; String d=date.format(new Date(h.time)); if(!d.equals(day)){day=d;labels.add("—— "+d+" ——");filtered.add(null);} labels.add((title.isEmpty()?url:title)+"\n"+url+"  "+time.format(new Date(h.time))); filtered.add(h); }
      list.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_list_item_1,labels));
    };
    list.setOnItemClickListener((parent, view, position, id) -> {
      BrowserDb.History entry = filtered.get(position);
      if (entry == null) return;
      web.loadUrl(entry.url);
      dialog.dismiss();
    });
    list.setOnItemLongClickListener((parent, view, position, id) -> {
      BrowserDb.History entry = filtered.get(position);
      if (entry == null) return true;
      new AlertDialog.Builder(this).setItems(new String[]{"打开", "删除"}, (choice, action) -> {
        if (action == 0) {
          web.loadUrl(entry.url);
          dialog.dismiss();
        } else {
          db.deleteHistory(entry.id);
          all.remove(entry);
          refresh.run();
        }
      }).show();
      return true;
    });
    search.addTextChangedListener(new android.text.TextWatcher(){public void beforeTextChanged(CharSequence s,int a,int b,int c){}public void onTextChanged(CharSequence s,int a,int b,int c){refresh.run();}public void afterTextChanged(android.text.Editable e){}});
    dialog.setOnShowListener(x -> {dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> new AlertDialog.Builder(this).setMessage("清除全部历史记录？").setPositiveButton("清除",(a,b)->{db.clearHistory();all.clear();refresh.run();}).setNegativeButton("取消",null).show()); refresh.run();});
    dialog.show();
  }

  void settings() {
    String[] names = {"AI 服务商","MCP 服务器","沙盒连接","历史记录","下载","页面内查找","分享网页",
        "电脑模式 · " + (prefs.getBoolean("desktop",false) ? "开启" : "关闭"),"开发者工具","广告拦截 · " + (blocking ? "开启" : "关闭"),"检查更新 · " + BuildConfig.VERSION_NAME, "AI 悬浮入口 · " + (aiButton.getVisibility()==View.VISIBLE ? "显示" : "隐藏"), accountLabel()};
    new AlertDialog.Builder(this).setTitle("auv 设置").setItems(names,(d,w) -> {
      switch (w) {
        case 0: provider(); break;
        case 1: mcpServers(); break;
        case 2: sandboxSettings(); break;
        case 3: history(); break;
        case 4: downloads(); break;
        case 5:
          EditText query = new EditText(this);
          new AlertDialog.Builder(this).setTitle("页面内查找").setView(query)
              .setPositiveButton("查找",(x,y) -> { web.findAllAsync(query.getText().toString()); findControls(); })
              .setNegativeButton("取消",null).show();
          break;
        case 6: if (web.getUrl()!=null) share(web.getUrl()); break;
        case 7: setDesktopMode(!prefs.getBoolean("desktop",false)); break;
        case 8: developerTools(); break;
        case 9: blocking=!blocking; prefs.edit().putBoolean("blocking",blocking).apply(); web.reload(); break;
        case 10: checkUpdate(true); break;
        case 11:
          boolean visible=aiButton.getVisibility()!=View.VISIBLE;
          aiButton.setVisibility(visible?View.VISIBLE:View.GONE);
          prefs.edit().putBoolean("ai.button",visible).apply();
          break;
        case 12: new AccountPage(this).show(); break;
      }
    }).setNegativeButton("返回",null).show();
  }

  void readPageColor(WebView tab,String url) {
    if (tab != web || !url.equals(tab.getUrl())) return;
    int request = ++themeRequest;
    tab.evaluateJavascript(PageTheme.READ_COLOR,raw -> {
      if (isDestroyed() || request != themeRequest || web != tab || !url.equals(tab.getUrl())) return;
      if (raw != null && raw.matches("\"#[0-9a-fA-F]{6}\"")) {
        applyPageColor(Color.parseColor(raw.substring(1,8)));
      }
    });
  }

  void applyPageColor(int color) {
    boolean darkIcons = androidx.core.graphics.ColorUtils.calculateLuminance(color) > 0.179;
    int foreground = darkIcons ? Color.BLACK : Color.WHITE;
    top.setBackgroundColor(color);
    statusSurface.setBackgroundColor(color);
    status.setBackgroundColor(color);
    status.setTextColor(foreground);
    searchIcon.setIconColor(foreground);
    goIcon.setIconColor(foreground);
    address.setBackground(rounded(androidx.core.graphics.ColorUtils.blendARGB(color,foreground,0.10f),20));
    address.setTextColor(foreground);
    address.setHintTextColor(foreground);
    androidx.core.view.WindowCompat.getInsetsController(getWindow(),statusSurface)
        .setAppearanceLightStatusBars(darkIcons);
  }

  void configureDesktop(WebView tab,boolean enabled) {
    WebSettings settings = tab.getSettings();
    settings.setUseWideViewPort(enabled);
    settings.setLoadWithOverviewMode(enabled);
    settings.setSupportZoom(true);
    String agent = WebSettings.getDefaultUserAgent(this);
    if (enabled) {
      agent = agent.replaceFirst("\\([^)]*Android[^)]*\\)","(X11; Linux x86_64)")
          .replace(" Mobile Safari/"," Safari/").replaceFirst(" Version/[^ ]+","");
    }
    settings.setUserAgentString(enabled ? agent : null);
    tab.setInitialScale(0);
  }

  void setDesktopMode(boolean enabled) {
    prefs.edit().putBoolean("desktop",enabled).apply();
    for (WebView tab : openTabs) {
      configureDesktop(tab,enabled);
      if (http(tab.getUrl())) tab.reload();
    }
  }

  void developerTools() {
    String[] items={"查看网页源码","执行 JavaScript","WebView 调试开关"};
    new AlertDialog.Builder(this).setTitle("开发者工具").setItems(items,(d,w)->{
      if (w==0) web.evaluateJavascript("document.documentElement.outerHTML", raw -> showSource(raw));
      else if (w==1) {
        EditText input=new EditText(this); input.setSingleLine(false); input.setHint("例如 document.title");
        new AlertDialog.Builder(this).setTitle("执行 JavaScript").setView(input).setPositiveButton("执行",(x,y)->web.evaluateJavascript(input.getText().toString(),r->showSource(r))).setNegativeButton("取消",null).show();
      } else { boolean enabled=!prefs.getBoolean("webview.debug",false); prefs.edit().putBoolean("webview.debug",enabled).apply(); WebView.setWebContentsDebuggingEnabled(enabled); Toast.makeText(this,"WebView 调试："+(enabled?"开启":"关闭"),0).show(); }
    }).setNegativeButton("返回",null).show();
  }

  void showSource(String raw) {
    String text=raw;
    if (text!=null && text.length()>=2 && text.startsWith("\"")) try { text=new org.json.JSONTokener(text).nextValue().toString(); } catch(Exception ignored) {}
    TextView out=new TextView(this); out.setText(text==null?"":text); out.setTextIsSelectable(true); out.setTextSize(11); out.setPadding(dp(12),dp(8),dp(12),dp(8));
    ScrollView scroll=new ScrollView(this); scroll.addView(out);
    new AlertDialog.Builder(this).setTitle("源码 / 结果").setView(scroll).setPositiveButton("复制",(d,w)->((ClipboardManager)getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("源码",out.getText()))).setNegativeButton("关闭",null).show();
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
        String message;
        if (e instanceof java.net.SocketTimeoutException) message = "连接或响应超时";
        else if (e instanceof java.net.UnknownHostException) message = "无法解析服务地址";
        else if (e instanceof javax.net.ssl.SSLException) message = "HTTPS 握手失败，请检查服务证书";
        else message = e instanceof IOException && e.getMessage() != null ? e.getMessage() : "响应格式或服务配置有误";
        runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) failure.accept(message); });
      }
    });
  }

  void message(String text) { Toast.makeText(this,text,Toast.LENGTH_LONG).show(); }

  void serviceSettings(boolean mcp) {
    String prefix = mcp ? "mcp" : "ai";
    LinearLayout panel = form();
    EditText endpoint = field(panel,mcp ? "MCP 服务地址" : "API Base URL（含 /v1）",
        prefs.getString(prefix+".url",mcp ? "" : "https://api.openai.com/v1"),false);
    String saved = "";
    try { saved = SecretStore.get(prefs,prefix+".token"); } catch (Exception ignored) { }
    EditText token = field(panel,mcp ? "Bearer Token（可选）" : "API Key（可选）",saved,true);
    EditText model = mcp ? null : field(panel,"对话模型",prefs.getString("ai.model","gpt-4o-mini"),false);
    EditText imageModel = mcp ? null : field(panel,"图像模型（生图用）",prefs.getString("ai.image.model",""),false);
    EditText videoModel = mcp ? null : field(panel,"视频模型（生视频用）",prefs.getString("ai.video.model",""),false);
    EditText imagePath = mcp ? null : field(panel,"图像接口路径（留空自动试探）",prefs.getString("ai.image.path",""),false);
    EditText videoPath = mcp ? null : field(panel,"视频接口路径（留空自动试探）",prefs.getString("ai.video.path",""),false);
    if (!mcp) {
      LinearLayout fetchRow = new LinearLayout(this);
      fetchRow.setOrientation(LinearLayout.HORIZONTAL);
      fetchRow.setGravity(Gravity.CENTER_VERTICAL);
      fetchRow.setPadding(0,dp(4),0,dp(4));
      Button chatFetch = control("对话","从模型列表里挑对话模型",() -> fetchModels(model,endpoint,token,"chat"));
      Button imageFetch = control("图像","从模型列表里挑图像模型",() -> fetchModels(imageModel,endpoint,token,"image"));
      Button videoFetch = control("视频","从模型列表里挑视频模型",() -> fetchModels(videoModel,endpoint,token,"video"));
      Button allFetch = control("全部","先拉一次完整模型列表",() -> fetchModels(null,endpoint,token,"all"));
      LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0,dp(40),1);
      fetchRow.addView(chatFetch,cell);
      fetchRow.addView(imageFetch,cell);
      fetchRow.addView(videoFetch,cell);
      fetchRow.addView(allFetch,cell);
      panel.addView(fetchRow);
      TextView fetchHint = tv("留空就按 /images/generations、/chat/completions、/videos、/video/generations 等常见写法逐个试，成功的路径会自动记住。模型名按服务商填，例如 grok-imagine-image、grok-imagine-video-1.5。");
      fetchHint.setTextSize(10);
      fetchHint.setGravity(Gravity.START);
      fetchHint.setPadding(dp(4),0,dp(4),dp(6));
      panel.addView(fetchHint);
    }
    TextView inlineStatus = null;
    if (mcp) {
      mcpInlineStatus = inlineStatus = tv("");
      inlineStatus.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
      inlineStatus.setPadding(dp(4),dp(4),dp(4),dp(4));
      inlineStatus.setOnClickListener(v -> checkMcp(true));
      panel.addView(inlineStatus,0,new LinearLayout.LayoutParams(-1,dp(34)));
      inlineStatus.setText(mcpStatus.getText());
      inlineStatus.setTextColor(mcpStatus.getCurrentTextColor());
      inlineStatus.setContentDescription(mcpError);
    }
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle(mcp ? "MCP 服务" : "OpenAI 兼容服务")
        .setView(panel).setPositiveButton("保存",null).setNegativeButton("取消",null)
        .setNeutralButton(mcp ? "查看工具" : "清除对话",(d,w) -> {

          if (mcp) discoverTools(); else resetChat();
        }).create();
    dialog.show();
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
      String url=endpoint.getText().toString().trim();
      if (!(mcp ? ServiceClient.mcpEndpoint(url) : ServiceClient.https(url))) {
        endpoint.setError(mcp ? "请输入 HTTPS，或局域网 HTTP 地址" : "请输入有效的 HTTPS 地址");
        return;
      }
      if (model != null && model.length()==0) { model.setError("请输入模型 ID"); return; }
      try {
        SharedPreferences.Editor change=prefs.edit().putString(prefix+".url",url);
        if (model != null) change.putString("ai.model",model.getText().toString().trim()).remove("key");
        if (imageModel != null) change.putString("ai.image.model",imageModel.getText().toString().trim());
        if (videoModel != null) change.putString("ai.video.model",videoModel.getText().toString().trim());
        if (imagePath != null) change.putString("ai.image.path",imagePath.getText().toString().trim());
        if (videoPath != null) change.putString("ai.video.path",videoPath.getText().toString().trim());
        SecretStore.put(change,prefix+".token",token.getText().toString().trim());
        change.apply();
        if (!mcp) resetChat();
        dialog.dismiss();
        if (mcp) checkMcp(true);
      } catch (Exception e) { message("无法安全保存凭据"); }
    });
  }

  /** kind: chat / image / video / all，按名字关键字过滤后再让用户挑。 */
  void fetchModels(EditText target,EditText endpoint,EditText token,String kind) {
    final String base = endpoint.getText().toString().trim();
    if (!ServiceClient.https(base)) { endpoint.setError("请输入有效的 HTTPS 地址"); return; }
    final String key = token.getText().toString().trim();
    message("正在拉取模型列表");
    request(() -> ServiceClient.models(base,key), ids -> {
      if (ids.length() == 0) { message("服务没有返回任何模型"); return; }
      java.util.ArrayList<String> filtered = new java.util.ArrayList<>();
      for (int i = 0; i < ids.length(); i++) {
        String name = ids.optString(i, "");
        if (name.isEmpty()) continue;
        if (matchesKind(name, kind)) filtered.add(name);
      }
      if (filtered.isEmpty()) {
        filtered.clear();
        for (int i = 0; i < ids.length(); i++) filtered.add(ids.optString(i, ""));
        message("模型名里没有能认出是图像模型的，下面列出全部 " + filtered.size() + " 个，自己挑");
      }
      final String[] names = filtered.toArray(new String[0]);
      new AlertDialog.Builder(this).setTitle(("all".equals(kind) ? "全部模型" : "可选模型") + " · 共 " + names.length + " 个")
          .setItems(names, (d, w) -> {
            if (target != null) target.setText(names[w]);
            else clipboardPut(names[w]);
          })
          .setNegativeButton("取消", null).show();
    }, error -> message("获取模型失败：" + error));
  }

  static boolean matchesKind(String name, String kind) {
    if ("all".equals(kind)) return true;
    String n = name.toLowerCase();
    if ("image".equals(kind)) {
      if (n.contains("video")) return false;
      String[] keys = {"image", "imagine", "dall-e", "flux", "stable-diffusion", "sd3", "sdxl",
          "seedream", "kolors", "midjourney", "mj", "ideogram", "recraft", "imagen", "gpt-4o-image",
          "qwen-image", "nano-banana", "cogview", "hidream", "t2i", "text2image", "playground",
          "banana", "gpt-image", "dall", "sd-", "sd_", "sdxl", "janus", "emu", "pixart", "lumina"};
      for (String k : keys) if (n.contains(k)) return true;
      return false;
    }
    if ("video".equals(kind)) {
      String[] keys = {"video", "sora", "veo", "kling", "wan2", "wanx", "hailuo", "minimax", "seedance",
          "runway", "pika", "luma", "cogvideo", "hunyuan-video", "vidu"};
      for (String k : keys) if (n.contains(k)) return true;
      return false;
    }
    String[] nonChat = {"image", "dall-e", "flux", "stable-diffusion", "sdxl", "seedream", "video", "sora",
        "veo", "kling", "hailuo", "seedance", "embedding", "tts", "whisper", "rerank", "moderation"};
    for (String k : nonChat) if (n.contains(k)) return false;
    return true;
  }

  private void clipboardPut(String text) {
    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("model", text));
    message("已复制：" + text);
  }

  void provider() { serviceSettings(false); }

  void sandboxSettings() {
    if (!Cloud.loggedIn(this)) {
      new AlertDialog.Builder(this).setTitle("沙盒连接")
          .setMessage("登录 auv 账号后才能使用隔离沙盒。")
          .setPositiveButton("账号",(d,w) -> new AccountPage(this).show())
          .setNegativeButton("关闭",null).show();
      return;
    }
    CheckBox enabled = new CheckBox(this);
    enabled.setText("允许 AI 在对话中调用 Python 沙盒");
    enabled.setChecked(prefs.getBoolean("sandbox.enabled", true));
    LinearLayout panel = form();
    panel.addView(enabled);
    TextView info = tv("每个任务独立容器，默认断网。附件数量、总大小、运行时长和产物空间由管理员后台统一设置。服务端未安装容器运行时或镜像时会拒绝执行。\n\n沙盒连接到当前 auv-cloud 服务，使用当前账号登录令牌。上传文件只在 AI 实际调用沙盒时发送。");
    info.setTextSize(13);
    info.setPadding(dp(4),dp(8),dp(4),dp(8));
    panel.addView(info);
    new AlertDialog.Builder(this).setTitle("沙盒连接").setView(panel)
        .setPositiveButton("保存",(d,w) -> {
          prefs.edit().putBoolean("sandbox.enabled",enabled.isChecked()).apply();
          if (agentPanel != null) agentPanel.setSandboxEnabled(enabled.isChecked());
          message(enabled.isChecked()?"沙盒已连接到 auv-cloud":"沙盒工具已关闭");
        }).setNeutralButton("测试连接",(d,w) -> request(() -> {
          org.json.JSONArray none = new org.json.JSONArray();
          return SandboxClient.run(this,"print('sandbox-ready')",none,"python");
        }, result -> message("沙盒可用 · " + result.optString("stdout").trim()),
            error -> message("沙盒连接失败：" + error))).setNegativeButton("关闭",null).show();
  }

  void mcpServers() {
    java.util.List<McpHub.Server> list = McpHub.load(prefs);
    AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("MCP 服务器");
    if (list.isEmpty()) {
      builder.setMessage("还没有添加 MCP 服务器。添加后，它的工具会自动出现在 AI 面板里。");
    } else {
      String[] items = new String[list.size()];
      for (int i=0;i<list.size();i++) {
        McpHub.Server server = list.get(i);
        items[i] = (server.enabled ? "● " : "○ ") + server.name + "\n" + server.url;
      }
      builder.setItems(items,(d,w) -> editServer(list,w));
    }
    builder.setNeutralButton("添加",(d,w) -> editServer(list,-1))
        .setPositiveButton("关闭",null)
        .setNegativeButton("测试",(d,w) -> checkMcp(true));
    builder.show();
  }

  void editServer(java.util.List<McpHub.Server> list,int index) {
    McpHub.Server server = index < 0 ? new McpHub.Server() : list.get(index);
    LinearLayout panel = form();
    EditText name = field(panel,"名称（会成为工具前缀）",server.name,false);
    EditText url = field(panel,"MCP 端点（Streamable HTTP）",server.url,false);
    EditText token = field(panel,"Bearer Token（可选）",server.token,true);
    CheckBox enabled = new CheckBox(this);
    enabled.setText("启用这个服务器");
    enabled.setChecked(server.enabled);
    panel.addView(enabled);
    AlertDialog dialog = new AlertDialog.Builder(this)
        .setTitle(index < 0 ? "添加 MCP 服务器" : "编辑 " + server.name)
        .setView(panel).setPositiveButton("保存",null).setNegativeButton("取消",null)
        .setNeutralButton(index < 0 ? " " : "删除",null).create();
    dialog.show();
    if (index >= 0) {
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
        new AlertDialog.Builder(this).setMessage("删除 " + server.name + "？")
            .setPositiveButton("删除",(a,b) -> { McpHub.remove(prefs,list,index); dialog.dismiss(); mcpServers(); checkMcp(false); })
            .setNegativeButton("取消",null).show();
      });
    } else {
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setVisibility(View.GONE);
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
      String n = name.getText().toString().trim();
      String u = url.getText().toString().trim();
      if (n.isEmpty()) n = "MCP" + (list.size() + 1);
      if (!ServiceClient.mcpEndpoint(u)) { url.setError("请输入 HTTPS，或局域网 HTTP 地址"); return; }
      server.name = n; server.url = u; server.token = token.getText().toString().trim(); server.enabled = enabled.isChecked();
      if (index < 0) list.add(server);
      McpHub.save(prefs,list);
      dialog.dismiss();
      message("已保存，正在测试连接");
      checkMcp(true);
    });
  }

  void checkMcp(boolean manual) {
    int check = ++mcpCheck;
    java.util.List<McpHub.Server> list = McpHub.load(prefs);
    if (list.isEmpty()) {
      updateMcpStatus("未连接",0xffa52630,"请先在设置 → MCP 服务器里添加端点。");
      return;
    }
    updateMcpStatus("连接中",0xff535e59,"正在与 MCP 服务握手。");
    request(() -> {
      StringBuilder good = new StringBuilder();
      StringBuilder bad = new StringBuilder();
      int tools = 0;
      for (McpHub.Server server : list) {
        if (!server.enabled) continue;
        try {
          ServiceClient.Mcp connection = new ServiceClient.Mcp(server.url,server.token);
          connection.connect();
          JSONObject result = connection.call("tools/list",new JSONObject());
          JSONArray found = result.optJSONArray("tools");
          tools += found == null ? 0 : found.length();
          good.append(server.name).append("(").append(connection.endpoint.replaceAll("^https?://[^/]+", "")).append(")");
        } catch (Exception e) {
          bad.append(server.name).append("：").append(e.getMessage() == null ? "失败" : e.getMessage()).append("\n");
        }
      }
      return new String[]{good.toString().trim(),bad.toString().trim(),String.valueOf(tools)};
    }, result -> {
      if (check != mcpCheck) return;
      if (result[1].isEmpty()) {
        updateMcpStatus("已连接 " + result[0] + " · " + result[2] + " 工具",0xff176144,"握手正常，工具已可被 AI 调用。");
      } else {
        updateMcpStatus("部分可用 " + result[0],0xffa52630,result[1]);
        if (manual) message("MCP：" + result[1]);
      }
    }, error -> {
      if (check != mcpCheck) return;
      updateMcpStatus("未连接",0xffa52630,error);
      if (manual) message("MCP 连接失败：" + error);
    });
  }

  void updateMcpStatus(String label,int color,String details) {
    String text = "●  MCP " + label;
    mcpStatus.setText(text);
    mcpStatus.setTextColor(color);
    if (mcpInlineStatus != null) {
      mcpInlineStatus.setText(text);
      mcpInlineStatus.setTextColor(color);
    }
    mcpError = details;
  }

  void discoverTools() {
    java.util.List<McpHub.Server> list = McpHub.load(prefs);
    if (list.isEmpty()) { message("请先添加 MCP 服务器"); return; }
    int check = ++mcpCheck;
    updateMcpStatus("连接中",0xff535e59,"正在读取 MCP 工具列表。");
    request(() -> {
      JSONArray tools = new JSONArray();
      StringBuilder bad = new StringBuilder();
      for (McpHub.Server server : list) {
        if (!server.enabled) continue;
        try {
          ServiceClient.Mcp connection = new ServiceClient.Mcp(server.url,server.token);
          connection.connect();
          String cursor = null;
          do {
            JSONObject params = new JSONObject();
            if (cursor != null) params.put("cursor",cursor);
            JSONObject result = connection.call("tools/list",params);
            JSONArray batch = result.getJSONArray("tools");
            for (int i=0;i<batch.length() && tools.length()<200;i++) {
              JSONObject tool = batch.getJSONObject(i);
              tool.put("server",server.name);
              tools.put(tool);
            }
            String next = result.optString("nextCursor","");
            if (next.equals(cursor)) break;
            cursor = next.isEmpty() ? null : next;
          } while (cursor != null && tools.length()<200);
        } catch (Exception e) {
          bad.append(server.name).append(" ").append(e.getMessage()).append("\n");
        }
      }
      return tools;
    }, tools -> {
      if (check != mcpCheck) return;
      updateMcpStatus("已连接",0xff176144,"已成功读取 MCP 工具列表。");
      showTools("",tools);
    }, error -> {
      if (check != mcpCheck) return;
      updateMcpStatus("未连接",0xffa52630,error);
      message("读取 MCP 工具失败：" + error);
    });
  }

  void showTools(String unused,JSONArray tools) {
    String[] names=new String[tools.length()+1];
    for (int i=0;i<tools.length();i++) {
      JSONObject tool=tools.optJSONObject(i);
      names[i]=(tool.optString("server","")+" · "+tool.optString("name"));
    }
    names[tools.length()]="沙盒连接 · Python 沙盒";
    new AlertDialog.Builder(this).setTitle("MCP 工具").setNegativeButton("关闭",null)
        .setItems(names,(d,w) -> {
          if (w==tools.length()) sandboxSettings();
          else toolDetails(tools.optJSONObject(w));
        }).show();
  }

  void toolDetails(JSONObject tool) {
    final String serverName=tool.optString("server","");
    LinearLayout panel=form();
    TextView details=new TextView(this);
    details.setText(tool.optString("description")+"\n\n"+tool.optString("inputSchema"));
    details.setTextSize(11);
    panel.addView(details);
    EditText args=new EditText(this);
    args.setHint("JSON 参数");
    args.setText("{}");
    panel.addView(args);
    ScrollView scroll=new ScrollView(this);
    scroll.addView(panel);
    new AlertDialog.Builder(this).setTitle(serverName+" · "+tool.optString("name")).setView(scroll).setNegativeButton("取消",null)
        .setPositiveButton("执行一次",(d,w) -> {
          JSONObject input;
          try { input=new JSONObject(args.getText().toString()); }
          catch (Exception e) { message("参数必须是 JSON 对象"); return; }
          final String toolName=tool.optString("name");
          McpHub.Server target=null;
          for (McpHub.Server server : McpHub.load(prefs)) if (server.name.equals(serverName)) target=server;
          if (target==null) { message("找不到服务器 "+serverName); return; }
          final McpHub.Server chosen=target;
          request(() -> {
            ServiceClient.Mcp connection=new ServiceClient.Mcp(chosen.url,chosen.token);
            connection.connect();
            return connection.call("tools/call",new JSONObject().put("name",toolName).put("arguments",input));
          }, result -> new AlertDialog.Builder(this).setTitle("工具结果").setMessage(result.toString())
              .setPositiveButton("关闭",null).show(),this::message);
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
    if (agentPanel!=null) agentPanel.reset();
  }

  void toggleAi() {
    if (agentPanel == null) agentPanel = new AgentPanel(this);
    if (agentPanel.isShowing()) agentPanel.hide();
    else agentPanel.show();
  }

  String accountLabel() {
    return Cloud.loggedIn(this) ? "账号 · " + Cloud.user(this) : "账号 · 未登录（点这里登录）";
  }

  void refreshAccountLabel() {
    if (status != null && status.getVisibility() == View.VISIBLE) status.requestLayout();
  }

  void afterLogin() {
    if (agentPanel != null && agentPanel.isShowing()) return;
  }

  void onSynced(int count) {
    prefs.edit().putInt("cloud.n", count).putLong("cloud.at", System.currentTimeMillis()).apply();
    status.setText("书签已同步 · " + count + " 条");
    status.setVisibility(View.VISIBLE);
    status.postDelayed(() -> {
      if (status.getText().toString().startsWith("书签已同步")) status.setVisibility(View.GONE);
    }, 4000);
  }

  void onSyncFailed(String error) {
    message("书签同步未完成。" + error);
  }

  void scheduleSync() { Cloud.scheduleSync(this); }

  void checkUpdate(boolean manual) {
    request(() -> Cloud.updateInfo(this), meta -> {
      String tag = meta.optString("version", "").trim();
      String link = meta.optString("url", "").trim();
      String notes = meta.optString("notes", "").trim();
      if (tag.isEmpty() || link.isEmpty()) {
        fallbackGithubUpdate(manual);
        return;
      }
      int remoteCode = versionCode(tag);
      if (remoteCode < 0) {
        fallbackGithubUpdate(manual);
        return;
      }
      if (remoteCode <= BuildConfig.VERSION_CODE) {
        fallbackGithubUpdate(manual);
        return;
      }
      String filename = "auv-" + tag.replaceAll("^v", "") + ".apk";
      status.setText("auv  ·  " + tag + " 可更新");
      status.setVisibility(View.VISIBLE);
      status.setOnClickListener(v -> checkUpdate(true));
      if (!manual) return;
      new AlertDialog.Builder(this).setTitle("更新到 " + tag)
          .setMessage((notes.isEmpty() ? "" : notes + "\n\n")
              + "下载完成后，在下载列表打开 APK，由 Android 安装器确认更新。")
          .setNegativeButton("取消", null)
          .setPositiveButton("下载", (d, w) ->
              download(link, null, null, "application/vnd.android.package-archive", filename)).show();
    }, error -> {
      if (manual) message("检查更新失败：" + error);
      else fallbackGithubUpdate(false);
    });
  }

  /** 后台没配版本时的旧路子（仓库公开才可用），失败就安静跳过。 */
  void fallbackGithubUpdate(boolean manual) {
    request(() -> ServiceClient.get("https://api.github.com/repos/jiaqing8090/auv-browser/releases/latest"), release -> {
      String tag = release.optString("tag_name");
      if (versionCode(tag) <= BuildConfig.VERSION_CODE) { if (manual) message("当前已是最新版本"); return; }
      JSONArray assets = release.optJSONArray("assets");
      String filename = "auv-" + tag.substring(1) + ".apk";
      String expected = "https://github.com/jiaqing8090/auv-browser/releases/download/" + tag + "/" + filename;
      for (int i = 0; assets != null && i < assets.length(); i++) {
        JSONObject asset = assets.optJSONObject(i);
        if (asset == null || !expected.equals(asset.optString("browser_download_url"))) continue;
        status.setText("auv  ·  " + tag + " 可更新");
        status.setVisibility(View.VISIBLE);
        status.setOnClickListener(v -> checkUpdate(true));
        if (manual) new AlertDialog.Builder(this).setTitle("更新到 " + tag)
            .setMessage("下载完成后，在下载列表打开 APK，由 Android 安装器确认更新。")
            .setNegativeButton("取消", null)
            .setPositiveButton("下载", (d, w) ->
                download(expected, null, null, "application/vnd.android.package-archive", filename)).show();
        return;
      }
      if (manual) message("发现新版本，APK 尚未发布");
    }, error -> { if (manual) message("检查更新失败：" + error); });
  }

  static int versionCode(String tag) {
    if (tag == null) return -1;
    tag = tag.trim().replaceFirst("(?i)^v", "");
    if (!tag.matches("[0-9]{1,4}\\.[0-9]{1,2}(\\.[0-9]{1,2})?")) return -1;
    String[] parts=tag.split("\\.");
    int patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
    return Integer.parseInt(parts[0])*10000+Integer.parseInt(parts[1])*100+patch;
  }
}
