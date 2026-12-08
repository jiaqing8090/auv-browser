package com.auv.browser;

import android.content.*;import android.database.sqlite.*;import android.database.Cursor;import java.util.*;

public class BrowserDb extends SQLiteOpenHelper {
  public BrowserDb(Context c){super(c,"auv.db",null,1);}
  public void onCreate(SQLiteDatabase d){d.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,url TEXT,time INTEGER)");d.execSQL("CREATE TABLE bookmarks(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,url TEXT,time INTEGER)");}
  public void onUpgrade(SQLiteDatabase d,int a,int b){}
  public void addHistory(String t,String u){if(u==null||u.isEmpty())return;getWritableDatabase().execSQL("INSERT INTO history(title,url,time) VALUES(?,?,?)",new Object[]{t,u,System.currentTimeMillis()});}
  public void addBookmark(String t,String u){getWritableDatabase().execSQL("INSERT INTO bookmarks(title,url,time) VALUES(?,?,?)",new Object[]{t,u,System.currentTimeMillis()});}
  static final class Bookmark {
    final long id;
    final String title, url;
    Bookmark(long id,String title,String url) { this.id=id; this.title=title; this.url=url; }
  }

  ArrayList<Bookmark> bookmarks() {
    ArrayList<Bookmark> items = new ArrayList<>();
    try (Cursor rows = getReadableDatabase().query("bookmarks",new String[]{"id","title","url"},null,null,null,null,"time DESC, id DESC")) {
      while (rows.moveToNext()) items.add(new Bookmark(rows.getLong(0),rows.getString(1),rows.getString(2)));
    }
    return items;
  }

  void updateBookmark(long id,String title,String url) {
    ContentValues values = new ContentValues();
    values.put("title",title);
    values.put("url",url);
    getWritableDatabase().update("bookmarks",values,"id=?",new String[]{Long.toString(id)});
  }

  void deleteBookmarks(Collection<Long> ids) {
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransaction();
    try {
      for (long id : ids) database.delete("bookmarks","id=?",new String[]{Long.toString(id)});
      database.setTransactionSuccessful();
    } finally { database.endTransaction(); }
  }
  static final class History {
    final long id; final String title, url; final long time;
    History(long id,String title,String url,long time){this.id=id;this.title=title;this.url=url;this.time=time;}
  }
  ArrayList<History> history(){
    ArrayList<History> items=new ArrayList<>();
    try(Cursor c=getReadableDatabase().query("history",new String[]{"id","title","url","time"},null,null,null,null,"time DESC, id DESC","300")){
      while(c.moveToNext()) items.add(new History(c.getLong(0),c.getString(1),c.getString(2),c.getLong(3)));
    }
    return items;
  }
  void deleteHistory(long id){getWritableDatabase().delete("history","id=?",new String[]{Long.toString(id)});}
  void clearHistory(){getWritableDatabase().delete("history",null,null);}
  public ArrayList<String[]> list(String table){ArrayList<String[]> r=new ArrayList<>();Cursor c=getReadableDatabase().query(table,new String[]{"title","url"},null,null,null,null,"time DESC","100");while(c.moveToNext())r.add(new String[]{c.getString(0),c.getString(1)});c.close();return r;}
}
