package com.auv.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/** 仿 Via 的取景框：正方形、四角粗角标、细边框、上下往返扫描线，帧外轻微压暗。 */
public class ScanOverlayView extends View {
  private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint scan = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final RectF box = new RectF();
  private final float dp;

  public ScanOverlayView(Context c, AttributeSet a) {
    super(c, a);
    dp = c.getResources().getDisplayMetrics().density;
    corner.setColor(Color.WHITE);
    corner.setStyle(Paint.Style.STROKE);
    corner.setStrokeWidth(dp * 4f);
    corner.setStrokeCap(Paint.Cap.ROUND);
    border.setColor(0x4DFFFFFF);
    border.setStyle(Paint.Style.STROKE);
    border.setStrokeWidth(dp * 1f);
    shade.setColor(0x38000000);
    scan.setShader(new LinearGradient(0, 0, 1, 0, new int[]{0x00FFFFFF, 0xE6FFFFFF, 0x00FFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
  }

  @Override protected void onDraw(Canvas c) {
    final int w = getWidth(), h = getHeight();
    if (w == 0 || h == 0) return;
    float size = Math.min(w * 0.76f, h * 0.52f);
    float left = (w - size) / 2f;
    float top = h * 0.465f - size / 2f;
    box.set(left, top, left + size, top + size);

    c.drawRect(0, 0, w, box.top, shade);
    c.drawRect(0, box.bottom, w, h, shade);
    c.drawRect(0, box.top, box.left, box.bottom, shade);
    c.drawRect(box.right, box.top, w, box.bottom, shade);

    c.drawRoundRect(box, dp * 4f, dp * 4f, border);

    final float len = dp * 26f, r = dp * 5f;
    drawCorner(c, box.left, box.top, 1, 1, len, r);
    drawCorner(c, box.right, box.top, -1, 1, len, r);
    drawCorner(c, box.left, box.bottom, 1, -1, len, r);
    drawCorner(c, box.right, box.bottom, -1, -1, len, r);

    final long period = 2600L;
    long t = System.currentTimeMillis() % period;
    float p = t < period / 2 ? t / (period / 2f) : (period - t) / (period / 2f);
    float y = box.top + dp * 8f + p * (box.height() - dp * 16f);
    scan.setShader(new LinearGradient(box.left, 0, box.right, 0, new int[]{0x00FFFFFF, 0xE6FFFFFF, 0x00FFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
    c.drawRect(box.left + dp * 2f, y, box.right - dp * 2f, y + dp * 2f, scan);

    postInvalidateOnAnimation();
  }

  private void drawCorner(Canvas c, float x, float y, int sx, int sy, float len, float r) {
    android.graphics.Path p = new android.graphics.Path();
    p.moveTo(x + sx * r, y + sy * len);
    p.lineTo(x + sx * r, y + sy * r);
    p.lineTo(x + sx * len, y + sy * r);
    c.drawPath(p, corner);
  }
}
