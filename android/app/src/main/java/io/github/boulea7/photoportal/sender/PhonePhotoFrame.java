package io.github.boulea7.photoportal.sender;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.widget.ImageView;

/** The three numbered centers define the same stable viewport that OpenXR fits every new photo inside. */
public final class PhonePhotoFrame extends ImageView {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path elbow = new Path();
    private final RectF frame = new RectF();
    private final float density;
    private boolean marked;

    public PhonePhotoFrame(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        int margin = Math.round(16 * density);
        setPadding(margin, margin, margin, margin);
        setScaleType(ScaleType.FIT_CENTER);
        setBackgroundColor(Color.BLACK);
    }

    public void setMarked(boolean value) {
        if (marked != value) { marked = value; invalidate(); }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!marked || getDrawable() == null) return;
        frame.set(getPaddingLeft(), getPaddingTop(), getWidth() - getPaddingRight(), getHeight() - getPaddingBottom());
        if (frame.width() <= 0 || frame.height() <= 0) return;
        // Fit-center uses the entire padded viewport, including letterbox space. Marking the bitmap edges would invalidate calibration on replacement.
        stroke(Color.BLACK, 3.5f);
        canvas.drawRect(frame, ink);
        stroke(Color.WHITE, 1.1f);
        canvas.drawRect(frame, ink);
        drawCorner(canvas, frame.left, frame.top, 1, 1, "1");
        drawCorner(canvas, frame.right, frame.top, -1, 1, "2");
        drawCorner(canvas, frame.right, frame.bottom, -1, -1, "3");
    }

    private void stroke(int color, float widthDp) {
        ink.setColor(color);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(widthDp * density);
        ink.setStrokeJoin(Paint.Join.ROUND);
        ink.setStrokeCap(Paint.Cap.ROUND);
    }

    private void drawCorner(Canvas canvas, float x, float y, int inwardX, int inwardY, String number) {
        float unit = Math.min(density, Math.min(frame.width(), frame.height()) / 76f);
        float arm = 26 * unit, radius = 10 * unit;
        elbow.reset();
        elbow.moveTo(x + inwardX * arm, y);
        elbow.lineTo(x, y);
        elbow.lineTo(x, y + inwardY * arm);
        stroke(Color.BLACK, 6);
        canvas.drawPath(elbow, ink);
        stroke(Color.WHITE, 2.5f);
        canvas.drawPath(elbow, ink);
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(Color.BLACK);
        canvas.drawCircle(x, y, radius + 2.5f * unit, ink);
        ink.setColor(Color.WHITE);
        canvas.drawCircle(x, y, radius + 1.3f * unit, ink);
        ink.setColor(Color.BLACK);
        canvas.drawCircle(x, y, radius, ink);
        ink.setTypeface(Typeface.DEFAULT_BOLD);
        ink.setColor(Color.WHITE);
        ink.setTextAlign(Paint.Align.CENTER);
        ink.setTextSize(14 * unit);
        canvas.drawText(number, x, y - (ink.ascent() + ink.descent()) / 2f, ink);
    }
}
