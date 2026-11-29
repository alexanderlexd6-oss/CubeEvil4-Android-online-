package com.ast.re4decomp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;

/**
 * The name and health panel of the online parallel mode: for each player the name and a heartbeat line in the colour of
 * his state (Fine green, Caution yellow, Danger red, dead grey), like the mock-up of the project owner (29.11.2026).
 * Reads CoreBridge.hud() (life and maximum of both players) every 250 ms.
 */
final class HudPanel extends View {
  private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path path = new Path();
  private int[] hud = {1200, 1200, 1200, 1200};
  private long t0 = System.currentTimeMillis();
  private final Runnable tick = new Runnable() {
    @Override public void run() {
      int[] h = OnlineMenu.hudValues();
      if (h != null && h.length >= 4) hud = h;
      invalidate();
      postDelayed(this, 120);
    }
  };

  HudPanel(Context c) {
    super(c);
    text.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    line.setStyle(Paint.Style.STROKE);
    line.setStrokeWidth(4f);
  }

  @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); post(tick); }

  @Override protected void onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow(); }

  private static String state(int life, int max) {
    if (life <= 0) return "DEAD";
    float r = max > 0 ? (float) life / max : 0f;
    return r > 0.5f ? "FINE" : r > 0.25f ? "CAUTION" : "DANGER";
  }

  private static int color(String s) {
    switch (s) {
      case "FINE": return 0xFF3CFF78;
      case "CAUTION": return 0xFFFFD23C;
      case "DANGER": return 0xFFFF4A3C;
      default: return 0xFF888888;
    }
  }

  @Override protected void onMeasure(int w, int h) {
    float d = getResources().getDisplayMetrics().density;
    setMeasuredDimension((int) (220 * d), (int) (84 * d));
  }

  @Override protected void onDraw(Canvas c) {
    float d = getResources().getDisplayMetrics().density;
    c.drawColor(0x66000000);
    java.util.List<String> names = OnlineMenu.roomNames();
    for (int p = 0; p < 2; p++) {
      float y = 4 * d + p * 40 * d;
      String name = p < names.size() ? names.get(p) : (p == 0 ? "Leon" : "Player 2");
      int life = hud[p * 2], max = hud[p * 2 + 1];
      String st = state(life, max);
      int col = color(st);
      text.setColor(0xFFEEE8DC);
      text.setTextSize(15 * d);
      c.drawText(name.length() > 14 ? name.substring(0, 14) : name, 6 * d, y + 16 * d, text);
      text.setColor(col);
      text.setTextSize(11 * d);
      c.drawText(st, 130 * d, y + 14 * d, text);
      // the heartbeat: a flat line with a spike, faster and flatter when hurt, flat when dead
      line.setColor(col);
      path.reset();
      float x0 = 6 * d, w = 208 * d, base = y + 30 * d, amp = st.equals("DEAD") ? 0 : (st.equals("DANGER") ? 5 : 9) * d;
      float speed = st.equals("DANGER") ? 700f : st.equals("CAUTION") ? 1000f : 1400f;
      float phase = ((System.currentTimeMillis() - t0) % (long) speed) / speed;
      path.moveTo(x0, base);
      for (int i = 0; i <= 40; i++) {
        float u = i / 40f, v = (u + 1f - phase) % 1f, off = 0;
        if (v > 0.45f && v < 0.5f) off = -amp * (v - 0.45f) / 0.05f;
        else if (v >= 0.5f && v < 0.55f) off = amp * 0.6f * ((v - 0.5f) / 0.05f - 1f) * -1f + 0;
        else if (v >= 0.55f && v < 0.6f) off = amp * 0.6f * (1f - (v - 0.55f) / 0.05f);
        path.lineTo(x0 + w * u, base + off);
      }
      c.drawPath(path, line);
    }
  }
}
