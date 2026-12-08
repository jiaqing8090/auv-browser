package com.auv.browser;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.journeyapps.barcodescanner.BarcodeCallback;
import com.journeyapps.barcodescanner.BarcodeResult;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;

/** 应用内扫码页，视觉对齐 Via：全屏预览 + 渐变标题栏 + 正方形取景框 + 底部两个圆钮。 */
public class ScanActivity extends Activity {
  private static final int CAMERA = 51, PICK = 52;
  private DecoratedBarcodeView scanner;
  private View topbar, flash, gallery, overlay;
  private boolean picking, torch, done;

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    getWindow().setStatusBarColor(0);
    getWindow().setNavigationBarColor(0);
    setContentView(R.layout.activity_scan);

    scanner = findViewById(R.id.barcode_scanner);
    overlay = findViewById(R.id.scan_overlay);
    topbar = findViewById(R.id.scan_topbar);
    flash = findViewById(R.id.scan_flash);
    gallery = findViewById(R.id.scan_gallery);

    int vfId = getResources().getIdentifier("zxing_viewfinder_view", "id", getPackageName());
    if (vfId != 0) {
      View builtIn = findViewById(vfId);
      if (builtIn != null) builtIn.setVisibility(View.INVISIBLE);
    }
    scanner.setStatusText("");

    applyInsets();
    scanner.decodeContinuous(new BarcodeCallback() {
      @Override public void barcodeResult(BarcodeResult r) {
        if (done || picking || r == null || r.getText() == null) return;
        done = true;
        scanner.pause();
        buzz();
        deliver(r.getText());
      }
      @Override public void possibleResultPoints(java.util.List<com.google.zxing.ResultPoint> p) {}
    });

    findViewById(R.id.scan_back).setOnClickListener(v -> finish());
    flash.setOnClickListener(v -> toggleTorch());
    gallery.setOnClickListener(v -> openGallery());
    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
    }
  }

  private void applyInsets() {
    final int topBase = (int) (getResources().getDisplayMetrics().density * 54);
    final int bottomBase = (int) (getResources().getDisplayMetrics().density * 32);
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.scan_root), (v, insets) -> {
      Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
      FrameLayout.LayoutParams tp = (FrameLayout.LayoutParams) topbar.getLayoutParams();
      tp.height = bars.top + topBase;
      topbar.setLayoutParams(tp);
      for (View btn : new View[]{flash, gallery}) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) btn.getLayoutParams();
        lp.bottomMargin = bars.bottom + bottomBase;
        btn.setLayoutParams(lp);
      }
      return insets;
    });
  }

  private void toggleTorch() {
    torch = !torch;
    try {
      if (torch) scanner.setTorchOn(); else scanner.setTorchOff();
    } catch (Exception e) {
      torch = false;
      toast("这台设备不支持手电筒");
    }
    ((ImageView) flash).setColorFilter(torch ? 0xFFFFD54F : 0xFFFFFFFF);
    flash.setAlpha(torch ? 1f : 0.92f);
  }

  private void openGallery() {
    picking = true;
    scanner.pause();
    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
    i.setType("image/*");
    i.addCategory(Intent.CATEGORY_OPENABLE);
    startActivityForResult(Intent.createChooser(i, "选择二维码图片"), PICK);
  }

  private void buzz() {
    try {
      Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
      if (v == null || !v.hasVibrator()) return;
      if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(28, 120));
      else v.vibrate(28);
    } catch (Exception ignored) {}
  }

  private void deliver(String text) {
    Intent out = new Intent();
    out.putExtra("scan_result", text);
    setResult(RESULT_OK, out);
    finish();
  }

  private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

  @Override protected void onResume() {
    super.onResume();
    if (scanner != null && !picking && !done
        && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanner.resume();
  }

  @Override protected void onPause() {
    if (scanner != null) {
      if (torch) { try { scanner.setTorchOff(); } catch (Exception ignored) {} }
      scanner.pause();
    }
    super.onPause();
  }

  @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) {
    super.onRequestPermissionsResult(r, p, g);
    if (r == CAMERA) {
      if (g.length > 0 && g[0] == PackageManager.PERMISSION_GRANTED) {
        scanner.resume();
      } else {
        toast("没有相机权限，无法扫描");
        finish();
      }
    }
  }

  @Override protected void onActivityResult(int r, int result, Intent data) {
    super.onActivityResult(r, result, data);
    if (r != PICK) return;
    picking = false;
    if (result == RESULT_OK && data != null && data.getData() != null) {
      try {
        String text = decode(data.getData());
        if (text != null && !text.isEmpty()) { buzz(); deliver(text); return; }
      } catch (Exception ignored) {}
      toast("图片里没有识别到二维码");
    }
    if (!done && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanner.resume();
  }

  private String decode(Uri u) throws Exception {
    Bitmap b = MediaStore.Images.Media.getBitmap(getContentResolver(), u);
    if (b == null) return null;
    try {
      int w = b.getWidth(), h = b.getHeight();
      int[] px = new int[w * h];
      b.getPixels(px, 0, w, 0, 0, w, h);
      BinaryBitmap image = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(w, h, px)));
      return new MultiFormatReader().decode(image).getText();
    } finally {
      b.recycle();
    }
  }
}
