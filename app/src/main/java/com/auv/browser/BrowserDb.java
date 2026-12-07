package com.auv.browser;

import android.content.*;import android.database.sqlite.*;import android.database.Cursor;import java.util.*;

public class BrowserDb extends SQLiteOpenHelper {
  public BrowserDb(Context c){super(c,"auv.db",null,1);}
  public void onCreate(SQLiteDatabase d){d.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,url TEXT,time INTEGER)");d.execSQL("CREATE TABLE bookmarks(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,url TEXT,time INTEGER)");}
  public void onUpgrade(SQLiteDatabase d,int a,int b){}
  public void addHistory(String t,String u){if(u==null||u.isEmpty())return;getWritableDatabase().execSQL("INSERT INTO history(title,url,time) VALUES(?,?,?)",new Object[]{t,u,System.currentTimeMillis()});}
  public void addBookmark(String t,String u){getWritableDatabase().execSQL("INSERT INTO bookmarks(title,url,time) VALUES(?,?,?)",new Object[]{t,u,System.currentTimeMillis()});}
  public void deleteBookmark(String u){getWritableDatabase().delete("bookmarks","url=?",new String[]{u});}
  public ArrayList<String[]> list(String table){ArrayList<String[]> r=new ArrayList<>();Cursor c=getReadableDatabase().query(table,new String[]{"title","url"},null,null,null,null,"time DESC","100");while(c.moveToNext())r.add(new String[]{c.getString(0),c.getString(1)});c.close();return r;}
}
