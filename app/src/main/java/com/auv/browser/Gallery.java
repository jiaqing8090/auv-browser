package com.auv.browser;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把生成结果写进系统相册目录：视频进 Movies/auv，图片进 Pictures/auv。
 * 这样相册、文件管理器、微信发送框都能直接看到，不用再钻 Android/data。
 */
final class Gallery {

  static final String VIDEO_FOLDER = "Movies/auv";
  static final String IMAGE_FOLDER = "Pictures/auv";

  /** 返回可播放/可分享的 Uri 字符串，失败返回 null（调用方退回应用私有目录）。 */
  static String publish(Context context, File source, String displayName, boolean video) {
    if (source == null || !source.exists() || source.length() == 0) return null;
    if (Build.VERSION.SDK_INT >= 29) {
      try {
        String uri = insertModern(context, source, displayName, video);
        if (uri != null) return uri;
      } catch (Exception ignored) {
      }
    }
    try {
      return writeLegacy(context, source, displayName, video);
    } catch (Exception ignored) {
      return null;
    }
  }

  private static String insertModern(Context context, File source, String displayName, boolean video) throws Exception {
    ContentResolver resolver = context.getContentResolver();
    ContentValues values = new ContentValues();
    values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
    values.put(MediaStore.MediaColumns.MIME_TYPE, mime(video));
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, video ? VIDEO_FOLDER : IMAGE_FOLDER);
    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri collection = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    Uri target = resolver.insert(collection, values);
    if (target == null) return null;
    try (OutputStream out = resolver.openOutputStream(target)) {
      if (out == null) throw new Exception("打不开写入流");
      copy(source, out);
    }
    ContentValues done = new ContentValues();
    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
    resolver.update(target, done, null, null);
    return target.toString();
  }

  private static String writeLegacy(Context context, File source, String displayName, boolean video) throws Exception {
    File dir = new File(Environment.getExternalStoragePublicDirectory(
        video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES), "auv");
    if (!dir.exists() && !dir.mkdirs()) throw new Exception("建不了目录");
    File dest = new File(dir, displayName);
    try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(dest)) {
      copy(in, out);
    }
    MediaScannerConnection.scanFile(context, new String[]{dest.getAbsolutePath()},
        new String[]{mime(video)}, null);
    return Uri.fromFile(dest).toString();
  }

  private static void copy(File source, OutputStream out) throws Exception {
    try (InputStream in = new FileInputStream(source)) {
      copy(in, out);
    }
  }

  private static void copy(InputStream in, OutputStream out) throws Exception {
    byte[] buffer = new byte[32768];
    int read;
    while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
    out.flush();
  }

  private static String mime(boolean video) {
    return video ? "video/mp4" : "image/png";
  }

  static String folder(boolean video) {
    return video ? VIDEO_FOLDER : IMAGE_FOLDER;
  }
}
