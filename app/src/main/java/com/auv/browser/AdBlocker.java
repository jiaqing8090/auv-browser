package com.auv.browser;

import android.content.*;import java.io.*;import java.util.*;

public class AdBlocker {
  private final HashSet<String> hosts=new HashSet<>();
  public AdBlocker(Context c){load(c);}
  private void load(Context c){try{InputStream in=c.getAssets().open("adblock_hosts.txt");BufferedReader r=new BufferedReader(new InputStreamReader(in));String s;while((s=r.readLine())!=null){s=s.trim().toLowerCase();if(!s.isEmpty()&&!s.startsWith("#"))hosts.add(s);}r.close();}catch(Exception e){Collections.addAll(hosts,"doubleclick.net","googlesyndication.com","googleadservices.com","adnxs.com","adsrvr.org","taboola.com","outbrain.com","criteo.com");}}
  public boolean block(String host){if(host==null)return false;host=host.toLowerCase();for(String x:hosts)if(host.equals(x)||host.endsWith("."+x))return true;return false;}
}
