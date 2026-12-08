package com.auv.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.widget.ImageButton;

final class ToolbarIcon extends ImageButton {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final String type;
    private int color;

    void setIconColor(int color) {
        this.color = color;
        invalidate();
    }
    private int count;

    ToolbarIcon(Context context, String type, String label, int color, Runnable click) {
        super(context);
        this.type = type;
        this.color = color;
        TypedValue ripple = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        setBackgroundResource(ripple.resourceId);
        setContentDescription(label);
        setOnClickListener(view -> click.run());
    }

    void setCount(int value) {
        count = value;
        setContentDescription("标签页，" + value + " 个");
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = getResources().getDisplayMetrics().density;
        canvas.save();
        canvas.translate(getWidth() / 2f - 12 * scale, getHeight() / 2f - 12 * scale);
        canvas.scale(scale, scale);
        paint.setColor(color);
        paint.setStrokeWidth(1.7f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        path.reset();
        switch (type) {
            case "back": line(canvas, 15, 5, 8, 12, 15, 19); break;
            case "forward": line(canvas, 9, 5, 16, 12, 9, 19); break;
            case "home":
                path.moveTo(4, 11); path.lineTo(12, 4); path.lineTo(20, 11);
                path.lineTo(20, 20); path.lineTo(4, 20); path.close();
                canvas.drawPath(path, paint);
                break;
            case "tabs":
                canvas.drawRoundRect(3, 4, 21, 20, 4, 4, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(11);
                canvas.drawText(Integer.toString(count), 12, 16, paint);
                break;
            case "menu":
                canvas.drawLine(4, 7, 20, 7, paint);
                canvas.drawLine(9, 12, 20, 12, paint);
                canvas.drawLine(4, 17, 20, 17, paint);
                break;
            case "go": line(canvas, 12, 6, 18, 12, 12, 18); canvas.drawLine(5, 12, 18, 12, paint); break;
            case "search": canvas.drawCircle(10, 10, 5.5f, paint); canvas.drawLine(14, 14, 19, 19, paint); break;
        }
        canvas.restore();
    }

    private void line(Canvas canvas, int x, int y, int midpointX, int midpointY, int endX, int endY) {
        path.moveTo(x, y);
        path.lineTo(midpointX, midpointY);
        path.lineTo(endX, endY);
        canvas.drawPath(path, paint);
    }
}
