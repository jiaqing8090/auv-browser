package com.auv.browser;

import android.app.*;import android.os.*;import android.content.*;import android.graphics.Color;import android.net.Uri;import android.view.*;import android.webkit.*;import android.widget.*;import com.google.android.material.floatingactionbutton.FloatingActionButton;import java.io.*;import java.net.*;import java.util.*;

public class MainActivity extends Activity {
  WebView web; EditText url; TextView status; FrameLayout root; AdBlocker blocker=new AdBlocker();
  public void onCreate(Bundle b){super.onCreate(b); buildUi(); checkUpdate();}
  void buildUi(){ root=new FrameLayout(this); LinearLayout box=new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
    LinearLayout bar=new LinearLayout(this); url=new EditText(this); url.setSingleLine(); url.setHint("搜索或输入网址"); bar.addView(url,new LinearLayout.LayoutParams(0,56,1)); Button go=new Button(this);go.setText("前往");bar.addView(go,new LinearLayout.LayoutParams(80,56));
    status=new TextView(this); status.setText("  auv  •  广告拦截开启"); status.setTextColor(Color.DKGRAY); box.addView(bar);box.addView(status,new LinearLayout.LayoutParams(-1,32));
    web=new WebView(this); WebSettings s=web.getSettings();s.setJavaScriptEnabled(true);s.setDomStorageEnabled(true);s.setSupportMultipleWindows(true);s.setBuiltInZoomControls(true);s.setDisplayZoomControls(false); web.setWebViewClient(new Client());web.setWebChromeClient(new WebChromeClient());
    box.addView(web,new LinearLayout.LayoutParams(-1,0,1)); root.addView(box); FloatingActionButton ai=new FloatingActionButton(this);ai.setContentDescription("AI");ai.setImageResource(android.R.drawable.ic_dialog_info);FrameLayout.LayoutParams fp=new FrameLayout.LayoutParams(64,64,Gravity.RIGHT|Gravity.BOTTOM);fp.setMargins(0,0,24,24);root.addView(ai,fp);ai.setOnClickListener(v->showAi());setContentView(root);go.setOnClickListener(v->load());url.setOnEditorActionListener((v,a,e)->{load();return true;});web.loadUrl("https://www.google.com"); }
  void load(){String x=url.getText().toString().trim();if(!x.matches("https?://.*"))x="https://www.google.com/search?q="+Uri.encode(x);web.loadUrl(x);}
  void showAi(){ final EditText q=new EditText(this);q.setHint("问问当前网页…");new AlertDialog.Builder(this).setTitle("auv AI").setMessage("AI Provider / MCP 可在设置中配置。当前页面上下文将仅在你发送问题后使用。ตรง").setView(q).setNegativeButton("关闭",null).setPositiveButton("发送",(d,w)->Toast.makeText(this,"请先在设置中配置 AI 服务",Toast.LENGTH_LONG).show()).show(); }
  void checkUpdate(){new Thread(()->{try{HttpURLConnection c=(HttpURLConnection)new URL("https://api.github.com/repos/jiaqing8090/auv-browser/releases/latest").openConnection();c.setRequestProperty("Accept","application/vnd.github+json");Scanner z=new Scanner(c.getInputStream()).useDelimiter("\\A");String t=z.hasNext()?z.next():"";if(!t.isEmpty()&&!t.contains("0.1.0"))runOnUiThread(()->status.setText("  auv  •  有新版本可用，请打开设置更新"));}catch(Exception ignored){}}).start();}
  class Client extends WebViewClient{public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r){return false;}public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest r){if(blocker.block(r.getUrl().getHost()))return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));return super.shouldInterceptRequest(v,r);}}
  public void onBackPressed(){if(web.canGoBack())web.goBack();else super.onBackPressed();}
  static class AdBlocker{Set<String> hosts=new HashSet<>(Arrays.asList("doubleclick.net","googlesyndication.com","googleadservices.com","adnxs.com","adsrvr.org","adform.net","adsafeprotected.com","taboola.com","outbrain.com","criteo.com"));boolean block(String h){if(h==null)return false;for(String x:hosts)if(h.equals(x)||h.endsWith("."+x))return true;return false;}}
}
