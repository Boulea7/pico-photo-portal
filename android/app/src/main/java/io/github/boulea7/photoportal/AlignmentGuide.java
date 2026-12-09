package io.github.boulea7.photoportal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Head-relative instructions for a room photo or the three marks on a physical phone. */
final class AlignmentGuide {
    private static final int WIDTH = 1200, HEIGHT = 480;
    private static final int INK = 0xff112d36, WHITE = 0xfff6fbfc, MUTED = 0xffbdced3;
    private static final int CURRENT = 0xffffce66, DONE = 0xff9ae5d5, TRACK = 0xff46616a;
    private static final String MARKS = "①②③";
    private static final Pattern STEP = Pattern.compile("([123])/3");
    private static final Pattern CONFIRMED = Pattern.compile("已对齐\\s*([①②③])");
    private static final Pattern PERCENT = Pattern.compile("(\\d{1,3})\\s*[%％]");

    private AlignmentGuide() {}

    static Bitmap render(String message) {
        int dot = message.indexOf('·');
        String prefix = dot >= 0 ? message.substring(0, dot).trim() : "";
        String instruction = dot >= 0 ? message.substring(dot + 1).trim() : message;
        boolean offline = prefix.equals("离线样片");
        boolean screen = prefix.equals("屏幕取景") || prefix.equals("确认画面")
                || prefix.equals("正在生成") || prefix.equals("屏幕照片");
        int height = screen ? 276 : offline ? 240 : HEIGHT;
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(INK);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke(paint, MUTED, 5);
        canvas.drawRoundRect(4, 4, WIDTH - 4, height - 4, 32, 32, paint);
        if (offline) {
            drawPhoto(canvas, paint, 62, 45, 225, 150);
            text(canvas, prefix, 342, 30, 792, 61, 43, MUTED, false);
            text(canvas, instruction, 338, 90, 801, 116, 67, WHITE, true);
            return bitmap;
        }
        if (screen) {
            drawScreenGuide(canvas, paint, prefix, instruction);
            return bitmap;
        }

        // The native prompt includes the next mark even while the previous mark awaits release.
        Matcher ordinal = STEP.matcher(message);
        int step = ordinal.find() ? Integer.parseInt(ordinal.group(1)) : 0;
        Matcher confirmed = CONFIRMED.matcher(message);
        boolean cornerConfirmed = confirmed.find();
        int completed = cornerConfirmed ? 1 + MARKS.indexOf(confirmed.group(1)) : Math.max(0, step - 1);
        boolean ready = step == 0 && message.contains("看向") && message.contains("捏")
                || message.contains("对齐完成") || message.contains("校准完成");
        if (ready || prefix.equals("已对齐")) completed = 3;
        else if (step == 0 && completed > 0 && completed < 3) step = completed + 1;
        int activeMark = completed == 3 ? 0 : step;
        drawPhone(canvas, paint, activeMark, completed);

        String heading = completed == 3 ? "相框已对齐" : step > 0 ? "相框对齐　" + step + "/3" : "手机与头显";
        text(canvas, heading, 401, 42, 746, 66, 43, MUTED, false);
        text(canvas, instruction, 397, 114, 751, 204, 65, WHITE, true);

        Matcher percentage = PERCENT.matcher(instruction);
        if (percentage.find()) {
            int value = Math.min(100, Integer.parseInt(percentage.group(1)));
            fill(paint, TRACK);
            canvas.drawRoundRect(401, 341, 1109, 359, 9, 9, paint);
            if (value > 0) {
                fill(paint, CURRENT);
                canvas.drawRoundRect(401, 341, 401 + 7.08f * value, 359, 9, 9, paint);
            }
            text(canvas, "等到提示松手再换角。", 401, 376, 748, 65, 37, MUTED, false);
        } else {
            String detail = "";
            if (ready) detail = "保持捏合，抬手后松开放置。";
            else if (cornerConfirmed && instruction.contains("松开")) {
                detail = completed == 3 ? "张开后，再在相框旁捏起。" : "下一处是手机上的 " + MARKS.charAt(completed) + "。";
            } else if (step > 0 && (instruction.contains("捏住") || instruction.contains("捏合"))) {
                detail = "用右手拇指和食指捏合，保持片刻。";
            }
            if (!detail.isEmpty()) text(canvas, detail, 401, 325, 748, 108, 41, MUTED, false);
        }
        return bitmap;
    }

    private static void drawScreenGuide(Canvas canvas, Paint paint, String stage, String instruction) {
        // These brackets are a camera symbol. The live or frozen image itself is rendered in space.
        stroke(paint, MUTED, 8);
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int x : new int[] {64, 200}) {
            for (int y : new int[] {77, 199}) {
                canvas.drawLine(x, y, x + (x == 64 ? 27 : -27), y, paint);
                canvas.drawLine(x, y, x, y + (y == 77 ? 27 : -27), paint);
            }
        }
        stroke(paint, WHITE, 8);
        switch (stage) {
            case "屏幕取景":
                canvas.drawCircle(132, 138, 22, paint);
                fill(paint, WHITE);
                canvas.drawCircle(132, 138, 5, paint);
                break;
            case "确认画面":
                canvas.drawLine(122, 116, 122, 160, paint);
                canvas.drawLine(142, 116, 142, 160, paint);
                break;
            case "正在生成":
                canvas.drawCircle(132, 138, 25, paint);
                canvas.drawLine(132, 122, 132, 138, paint);
                canvas.drawLine(132, 138, 143, 145, paint);
                break;
            case "屏幕照片":
                canvas.drawLine(110, 137, 125, 152, paint);
                canvas.drawLine(125, 152, 156, 120, paint);
                break;
        }
        text(canvas, stage, 262, 22, 880, 60, 43, MUTED, false);
        int split = instruction.indexOf('·');
        if (split < 0) {
            text(canvas, instruction, 258, 80, 892, 157, 64, WHITE, true);
        } else {
            text(canvas, instruction.substring(0, split).trim(), 258, 77, 892, 103, 64, WHITE, true);
            text(canvas, instruction.substring(split + 1).trim(), 262, 181, 884, 73, 45, MUTED, false);
        }
    }

    private static void drawPhone(Canvas canvas, Paint paint, int active, int completed) {
        fill(paint, 0xff16252c);
        canvas.drawRoundRect(53, 34, 343, 446, 39, 39, paint);
        stroke(paint, MUTED, 5);
        canvas.drawRoundRect(53, 34, 343, 446, 39, 39, paint);
        drawPhoto(canvas, paint, 96, 110, 204, 260);
        drawMark(canvas, paint, 96, 110, 1, active, completed);
        drawMark(canvas, paint, 300, 110, 2, active, completed);
        drawMark(canvas, paint, 300, 370, 3, active, completed);
    }

    private static void drawPhoto(Canvas canvas, Paint paint, int x, int y, int width, int height) {
        fill(paint, 0xff496975);
        canvas.drawRect(x, y, x + width, y + height, paint);
        fill(paint, 0xffcbdce0);
        canvas.drawCircle(x + .71f * width, y + .27f * height, .083f * Math.min(width, height), paint);
        Path hills = new Path();
        hills.moveTo(x, y + .71f * height);
        hills.lineTo(x + .31f * width, y + .40f * height);
        hills.lineTo(x + .54f * width, y + .60f * height);
        hills.lineTo(x + .73f * width, y + .47f * height);
        hills.lineTo(x + width, y + .70f * height);
        hills.lineTo(x + width, y + height);
        hills.lineTo(x, y + height);
        hills.close();
        fill(paint, 0xff73928f);
        canvas.drawPath(hills, paint);
        stroke(paint, WHITE, 7);
        canvas.drawRect(x, y, x + width, y + height, paint);
    }

    private static void drawMark(Canvas canvas, Paint paint, int x, int y, int number, int active, int completed) {
        boolean checked = number <= completed;
        int color = checked ? DONE : number == active ? CURRENT : WHITE;
        fill(paint, checked || number == active ? color : INK);
        canvas.drawCircle(x, y, 32, paint);
        stroke(paint, color, 4);
        canvas.drawCircle(x, y, 32, paint);
        if (number == active) {
            stroke(paint, CURRENT, 5);
            canvas.drawCircle(x, y, 42, paint);
        }
        fill(paint, checked || number == active ? INK : WHITE);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize(41);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(Integer.toString(number), x, y - (paint.ascent() + paint.descent()) * .5f, paint);
        if (checked) {
            fill(paint, INK);
            canvas.drawCircle(x + 26, y + 23, 17, paint);
            stroke(paint, DONE, 5);
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(x + 17, y + 23, x + 23, y + 29, paint);
            canvas.drawLine(x + 23, y + 29, x + 35, y + 15, paint);
        }
    }

    private static void text(Canvas canvas, String value, int x, int y, int width, int height,
                             int initialSize, int color, boolean bold) {
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setColor(color);
        paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        StaticLayout lines;
        int size = initialSize;
        paint.setTextSize(initialSize);
        float naturalWidth = paint.measureText(value);
        // A short cue can usually keep its final word on the line with a small size adjustment.
        if (naturalWidth > width && naturalWidth < width * 1.18f) {
            size = (int) (initialSize * width / naturalWidth);
        }
        do {
            paint.setTextSize(size);
            lines = StaticLayout.Builder.obtain(value, 0, value.length(), paint, width)
                    .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).build();
            size -= 3;
        } while (lines.getHeight() > height && size >= 20);
        canvas.save();
        canvas.translate(x, y + Math.max(0, (height - lines.getHeight()) * .5f));
        lines.draw(canvas);
        canvas.restore();
    }

    private static void fill(Paint paint, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
    }

    private static void stroke(Paint paint, int color, int width) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeWidth(width);
    }
}
