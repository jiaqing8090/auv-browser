package com.auv.browser;

import android.content.*;import android.database.sqlite.*;import android.database.Cursor;import java.util.*;
import org.json.*;

public class BrowserDb extends SQLiteOpenHelper {
  public BrowserDb(Context c){super(c,"auv.db",null,2);}

  @Override public void onCreate(SQLiteDatabase d){
    d.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,url TEXT,time INTEGER)");
    d.execSQL("CREATE TABLE bookmarks(id INTEGER PRIMARY KEY AUTOINCREMENT,title TEXT,url TEXT,time INTEGER,uid TEXT,dirty INTEGER DEFAULT 1,deleted INTEGER DEFAULT 0)");
    d.execSQL("CREATE INDEX idx_bm_uid ON bookmarks(uid)");
  }

  @Override public void onUpgrade(SQLiteDatabase d,int a,int b){
    if (a < 2) {
      try { d.execSQL("ALTER TABLE bookmarks ADD COLUMN uid TEXT"); } catch (Exception ignored) {}
      try { d.execSQL("ALTER TABLE bookmarks ADD COLUMN dirty INTEGER DEFAULT 1"); } catch (Exception ignored) {}
      try { d.execSQL("ALTER TABLE bookmarks ADD COLUMN deleted INTEGER DEFAULT 0"); } catch (Exception ignored) {}
      try { d.execSQL("CREATE INDEX idx_bm_uid ON bookmarks(uid)"); } catch (Exception ignored) {}
      try (Cursor rows = d.rawQuery("SELECT id FROM bookmarks WHERE uid IS NULL OR uid=''",null)) {
        ArrayList<Long> ids = new ArrayList<>();
        while (rows.moveToNext()) ids.add(rows.getLong(0));
        for (long id : ids) d.execSQL("UPDATE bookmarks SET uid=? WHERE id=?",new Object[]{newUid(),id});
      }
    }
  }

  static String newUid() { return UUID.randomUUID().toString().replace("-",""); }

  public void addHistory(String t,String u){if(u==null||u.isEmpty())return;getWritableDatabase().execSQL("INSERT INTO history(title,url,time) VALUES(?,?,?)",new Object[]{t,u,System.currentTimeMillis()});}

  public void addBookmark(String t,String u){
    if (u==null||u.isEmpty()) return;
    SQLiteDatabase db=getWritableDatabase();
    db.beginTransaction();
    try {
      long now = Math.max(System.currentTimeMillis(), nextBookmarkStamp());
      try (Cursor c=db.rawQuery("SELECT id FROM bookmarks WHERE url=? AND deleted=0",new String[]{u})) {
        if (c.moveToNext()) {
          db.execSQL("UPDATE bookmarks SET title=?,time=?,dirty=1 WHERE id=?",new Object[]{t,now,c.getLong(0)});
        } else {
          db.execSQL("INSERT INTO bookmarks(title,url,time,uid,dirty,deleted) VALUES(?,?,?,?,1,0)",
              new Object[]{t,u,now,newUid()});
        }
      }
      db.setTransactionSuccessful();
    } finally { db.endTransaction(); }
  }

  static final class Bookmark {
    final long id;
    final String title, url;
    Bookmark(long id,String title,String url) { this.id=id; this.title=title; this.url=url; }
  }

  ArrayList<Bookmark> bookmarks() {
    ArrayList<Bookmark> items = new ArrayList<>();
    try (Cursor rows = getReadableDatabase().query("bookmarks",new String[]{"id","title","url"},"deleted=0",null,null,null,"time DESC, id DESC",null)) {
      while (rows.moveToNext()) items.add(new Bookmark(rows.getLong(0),rows.getString(1),rows.getString(2)));
    }
    return items;
  }

  int bookmarkCount() {
    try (Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM bookmarks WHERE deleted=0",null)) {
      return c.moveToNext()?c.getInt(0):0;
    }
  }

  void updateBookmark(long id,String title,String url) {
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      long now = Math.max(System.currentTimeMillis(), nextBookmarkStamp());
      db.execSQL("UPDATE bookmarks SET title=?,url=?,time=?,dirty=1 WHERE id=? AND deleted=0",
          new Object[]{title,url,now,id});
      db.setTransactionSuccessful();
    } finally { db.endTransaction(); }
  }

  /** 让同一设备的新操作按时间排序，包括同一毫秒内的编辑和删除。 */
  private long nextBookmarkStamp() {
    try (Cursor c = getReadableDatabase().rawQuery("SELECT MAX(time) FROM bookmarks", null)) {
      if (c.moveToNext()) return c.getLong(0) + 1;
    }
    return System.currentTimeMillis();
  }

  /** 软删除：留墓碑给云端同步，同步成功后才真正消失。 */
  void deleteBookmarks(Collection<Long> ids) {
    SQLiteDatabase database = getWritableDatabase();
    database.beginTransaction();
    try {
      long now = Math.max(System.currentTimeMillis(), nextBookmarkStamp());
      for (long id : ids) database.execSQL("UPDATE bookmarks SET deleted=1,dirty=1,time=? WHERE id=?",new Object[]{now,id});
      database.setTransactionSuccessful();
    } finally { database.endTransaction(); }
  }

  JSONArray dirtyBookmarks() {
    JSONArray out = new JSONArray();
    try (Cursor c=getReadableDatabase().rawQuery(
        "SELECT uid,url,title,time,deleted FROM bookmarks WHERE dirty=1 OR dirty IS NULL",null)) {
      while (c.moveToNext()) {
        try {
          out.put(new JSONObject().put("uid",c.getString(0)==null?newUid():c.getString(0))
              .put("url",c.getString(1)==null?"":c.getString(1))
              .put("title",c.getString(2)==null?"":c.getString(2))
              .put("at",c.getLong(3))
              .put("deleted",c.getInt(4)==1));
        } catch (JSONException ignored) {}
      }
    }
    return out;
  }

  /** 合并云端结果：uid 命中则按时间取新，未命中且未删除则插入。 */
  void applyCloud(JSONArray items) {
    if (items == null) return;
    SQLiteDatabase db = getWritableDatabase();
    db.beginTransaction();
    try {
      for (int i=0;i<items.length();i++) {
        JSONObject item = items.optJSONObject(i);
        if (item == null) continue;
        String uid = item.optString("uid","");
        if (uid.isEmpty()) continue;
        long at = item.optLong("at",0);
        boolean deleted = item.optBoolean("deleted", false) || item.optInt("deleted", 0) == 1;
        try (Cursor c=db.rawQuery("SELECT id,time FROM bookmarks WHERE uid=?",new String[]{uid})) {
          if (c.moveToNext()) {
            long id = c.getLong(0), localAt = c.getLong(1);
            if (at < localAt) continue;
            if (at == localAt && deleted) {
              db.execSQL("UPDATE bookmarks SET dirty=0 WHERE id=?",new Object[]{id});
              continue;
            }
            if (deleted) db.execSQL("DELETE FROM bookmarks WHERE id=?",new Object[]{id});
            else db.execSQL("UPDATE bookmarks SET title=?,url=?,time=?,dirty=0,deleted=0 WHERE id=?",
                new Object[]{item.optString("title",""),item.optString("url",""),at,id});
          } else if (!deleted) {
            db.execSQL("INSERT INTO bookmarks(title,url,time,uid,dirty,deleted) VALUES(?,?,?,?,0,0)",
                new Object[]{item.optString("title",""),item.optString("url",""),at,uid});
          }
        }
      }
      db.setTransactionSuccessful();
    } finally { db.endTransaction(); }
  }

  void markAllBookmarksDirty() {
    getWritableDatabase().execSQL("UPDATE bookmarks SET dirty=1");
  }

  void clearSynced() { getWritableDatabase().execSQL("DELETE FROM bookmarks WHERE deleted=1 AND dirty=0"); }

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
