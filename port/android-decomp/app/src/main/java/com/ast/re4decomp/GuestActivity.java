package com.ast.re4decomp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * The screen of a guest of an online room (28.11.2026). The game runs only on the host's device; this screen shows the
 * pictures of it that the host sends (OnlineNet FRM) and sends this device's controller (touch pad or a gamepad) back
 * (OnlineNet PAD). On the host the guest's controller is player 2, the second Leon (patches 0260..0264).
 * Until the host presses "Dejar entrar a los jugadores" the screen only watches ("Cargando...").
 */
public final class GuestActivity extends Activity implements OnlineMenu.FrameSink {
  private static volatile GuestActivity current;

  private final Handler main = new Handler(Looper.getMainLooper());
  private ImageView picture;
  private TextView status, names;
  private PadView pad;
  private boolean seenFrame, letIn, finished;
  private int[] lastSent = new int[7];
  private long lastSentMs;
  // gamepad
  private int padButtons;
  private float gx, gy, gcx, gcy, glt, grt;

  /** The host lets the guests in: the controller counts from now. */
  static void letIn() {
    GuestActivity g = current;
    if (g != null) g.main.post(g::setLetIn);
  }

  static void roomClosed(String why) {
    GuestActivity g = current;
    if (g != null) g.main.post(() -> {
      Toast.makeText(g, why, Toast.LENGTH_LONG).show();
      g.finish();
    });
  }

  private void setLetIn() {
    letIn = true;
    refreshStatus();
  }

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(0xFF000000);
    picture = new ImageView(this);
    picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
    root.addView(picture, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    pad = new PadView(this);
    root.addView(pad, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    names = new TextView(this);
    names.setTextColor(0xFFFFFFFF);
    names.setShadowLayer(4, 0, 0, 0xFF000000);
    names.setTextSize(14);
    names.setPadding(dp(12), dp(8), dp(12), 0);
    root.addView(names, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.TOP | Gravity.CENTER_HORIZONTAL));
    HudPanel hudPanel = new HudPanel(this);
    FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT);
    hudLp.setMargins(0, dp(4), dp(4), 0);
    root.addView(hudPanel, hudLp);
    android.widget.Button chatButton = new android.widget.Button(this);
    chatButton.setText("Chat");
    chatButton.setAllCaps(false);
    chatButton.setAlpha(0.8f);
    chatButton.setOnClickListener(v -> OnlineMenu.showChat(this));
    FrameLayout.LayoutParams chatLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT);
    chatLp.setMargins(dp(4), dp(4), 0, 0);
    root.addView(chatButton, chatLp);
    status = new TextView(this);
    status.setTextColor(0xFFFFFFFF);
    status.setShadowLayer(6, 0, 0, 0xFF000000);
    status.setTextSize(20);
    status.setGravity(Gravity.CENTER);
    root.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.CENTER));
    setContentView(root);
    Immersive.apply(getWindow());
    current = this;
    OnlineMenu.setFrameSink(this);
    refreshStatus();
    main.post(tick);
  }

  @Override public void onWindowFocusChanged(boolean focus) {
    super.onWindowFocusChanged(focus);
    if (focus) Immersive.apply(getWindow());
  }

  private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

  private void refreshStatus() {
    if (!seenFrame) status.setText("Cargando…\nel host está preparando la partida");
    else if (!letIn) status.setText("Esperando a que el host te deje entrar…");
    else status.setText("");
    names.setText(OnlineMenu.playersText());
  }

  /** A picture of the host's game (from the network thread). */
  @Override public void frame(byte[] jpeg) {
    final Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
    if (bmp == null) return;
    main.post(() -> {
      if (finished) return;
      picture.setImageBitmap(bmp);
      if (!seenFrame) {
        seenFrame = true;
        refreshStatus();
      }
    });
  }

  /** About 30 times a second: this device's controller to the host (only changes, and every half second as a sign of life). */
  private final Runnable tick = new Runnable() {
    @Override public void run() {
      if (finished) return;
      main.postDelayed(this, 33);
      if (!letIn) return;
      int[] p = current();
      long now = android.os.SystemClock.uptimeMillis();
      if (!java.util.Arrays.equals(p, lastSent) || now - lastSentMs > 500) {
        lastSent = p;
        lastSentMs = now;
        OnlineMenu.sendGuestPad(p);
      }
    }
  };

  /** The touch pad and the gamepad together, in the 7 numbers of CoreBridge.pad2. */
  private int[] current() {
    int[] t = pad.state();
    int buttons = t[0] | padButtons;
    int lx = Math.abs(gx) > Math.abs(t[1]) / 101f ? Math.round(gx * 101f) : t[1];
    int ly = Math.abs(gy) > Math.abs(t[2]) / 101f ? Math.round(-gy * 101f) : t[2];
    int rx = Math.round(gcx * 92f), ry = Math.round(-gcy * 92f);
    int lt = Math.max(t[5], Math.round(glt * 255f)), rt = Math.max(t[6], Math.round(grt * 255f));
    if (lt > 217) buttons |= 0x0040;
    if (rt > 217) buttons |= 0x0020;
    return new int[] {buttons, lx, ly, rx, ry, lt, rt};
  }

  // ----------------------------------------------------------------------------------------------------- gamepad

  private static int bit(int keyCode) {
    switch (keyCode) {
      case KeyEvent.KEYCODE_BUTTON_A: return 0x0100;
      case KeyEvent.KEYCODE_BUTTON_B: return 0x0200;
      case KeyEvent.KEYCODE_BUTTON_X: return 0x0400;
      case KeyEvent.KEYCODE_BUTTON_Y: return 0x0800;
      case KeyEvent.KEYCODE_BUTTON_START: return 0x1000;
      case KeyEvent.KEYCODE_BUTTON_L1: return 0x0040;
      case KeyEvent.KEYCODE_BUTTON_R1: return 0x0020;
      case KeyEvent.KEYCODE_BUTTON_Z: return 0x0010;
      case KeyEvent.KEYCODE_DPAD_LEFT: return 0x0001;
      case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x0002;
      case KeyEvent.KEYCODE_DPAD_DOWN: return 0x0004;
      case KeyEvent.KEYCODE_DPAD_UP: return 0x0008;
      default: return 0;
    }
  }

  @Override public boolean dispatchKeyEvent(KeyEvent e) {
    if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
    int b = bit(e.getKeyCode());
    if (b == 0 && e.getKeyCode() != KeyEvent.KEYCODE_BUTTON_L2 && e.getKeyCode() != KeyEvent.KEYCODE_BUTTON_R2) {
      return super.dispatchKeyEvent(e);
    }
    boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
    if (b != 0) padButtons = down ? (padButtons | b) : (padButtons & ~b);
    if (e.getKeyCode() == KeyEvent.KEYCODE_BUTTON_L2) glt = down ? 1f : 0f;
    if (e.getKeyCode() == KeyEvent.KEYCODE_BUTTON_R2) grt = down ? 1f : 0f;
    return true;
  }

  @Override public boolean onGenericMotionEvent(MotionEvent e) {
    if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && e.getAction() == MotionEvent.ACTION_MOVE) {
      gx = dead(e.getAxisValue(MotionEvent.AXIS_X));
      gy = dead(e.getAxisValue(MotionEvent.AXIS_Y));
      gcx = dead(e.getAxisValue(MotionEvent.AXIS_Z));
      gcy = dead(e.getAxisValue(MotionEvent.AXIS_RZ));
      glt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
      grt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
      float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X), hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
      padButtons = (padButtons & ~0x000F) | (hx < -0.5f ? 1 : 0) | (hx > 0.5f ? 2 : 0) | (hy > 0.5f ? 4 : 0) | (hy < -0.5f ? 8 : 0);
      return true;
    }
    return super.onGenericMotionEvent(e);
  }

  private static float dead(float v) { return Math.abs(v) < 0.15f ? 0f : Math.max(-1f, Math.min(1f, v)); }

  @Override public void onBackPressed() {
    // back leaves the room
    OnlineMenu.leaveRoom();
    finish();
  }

  @Override protected void onDestroy() {
    finished = true;
    if (current == this) current = null;
    OnlineMenu.setFrameSink(null);
    super.onDestroy();
  }

  // ------------------------------------------------------------------------------------------------- touch pad

  /** A simple pad: a stick on the left half (it appears where the finger goes down), A B X Y on the right, L and R. */
  private static final class PadView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG),
        text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final String[] NAMES = {"A", "B", "X", "Y", "L", "R", "START"};
    private static final int[] BITS = {0x0100, 0x0200, 0x0400, 0x0800, 0x0040, 0x0020, 0x1000};
    private final float[] cx = new float[7], cy = new float[7];
    private float radius, sr;
    private final int[] role = new int[16];            // per pointer id: -1 none, 100 stick, else the button
    private float stickX0, stickY0, stickX, stickY;
    private boolean stickOn;
    private int held;

    PadView(Context c) {
      super(c);
      float d = c.getResources().getDisplayMetrics().density;
      radius = 34 * d;
      sr = 56 * d;
      fill.setStyle(Paint.Style.FILL);
      line.setStyle(Paint.Style.STROKE);
      line.setStrokeWidth(2 * d);
      text.setTextAlign(Paint.Align.CENTER);
      text.setTextSize(16 * d);
      java.util.Arrays.fill(role, -1);
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
      float d = getResources().getDisplayMetrics().density;
      cx[0] = w - 80 * d; cy[0] = h - 70 * d;      // A
      cx[1] = w - 155 * d; cy[1] = h - 45 * d;     // B
      cx[2] = w - 45 * d; cy[2] = h - 140 * d;     // X
      cx[3] = w - 130 * d; cy[3] = h - 125 * d;    // Y
      cx[4] = 60 * d; cy[4] = 38 * d;              // L
      cx[5] = w - 60 * d; cy[5] = 38 * d;          // R
      cx[6] = w - 60 * d; cy[6] = 100 * d;         // START
    }

    int[] state() {
      float lx = 0, ly = 0;
      if (stickOn) {
        float dx = (stickX - stickX0) / sr, dy = (stickY - stickY0) / sr;
        float m = (float) Math.sqrt(dx * dx + dy * dy);
        if (m > 1f) { dx /= m; dy /= m; }
        lx = dx; ly = dy;
      }
      boolean l = (held & 0x0040) != 0, r = (held & 0x0020) != 0;
      return new int[] {held, Math.round(lx * 101f), Math.round(-ly * 101f), 0, 0, l ? 255 : 0, r ? 255 : 0};
    }

    private int hit(float x, float y) {
      for (int i = 0; i < 7; i++) {
        float rr = i >= 4 ? radius * 0.9f : radius;
        if ((x - cx[i]) * (x - cx[i]) + (y - cy[i]) * (y - cy[i]) <= rr * rr * 1.4f) return i;
      }
      return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
      int act = e.getActionMasked();
      int idx = e.getActionIndex();
      if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
        int id = e.getPointerId(idx);
        if (id < 16) {
          float x = e.getX(idx), y = e.getY(idx);
          int h = hit(x, y);
          if (h >= 0) {
            role[id] = h;
            held |= BITS[h];
          } else if (x < getWidth() * 0.5f && !stickOn) {
            role[id] = 100;
            stickOn = true;
            stickX0 = stickX = x;
            stickY0 = stickY = y;
          }
        }
      } else if (act == MotionEvent.ACTION_MOVE) {
        for (int i = 0; i < e.getPointerCount(); i++) {
          int id = e.getPointerId(i);
          if (id < 16 && role[id] == 100) {
            stickX = e.getX(i);
            stickY = e.getY(i);
          }
        }
      } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP || act == MotionEvent.ACTION_CANCEL) {
        int id = e.getPointerId(idx);
        if (act == MotionEvent.ACTION_CANCEL) {
          java.util.Arrays.fill(role, -1);
          held = 0;
          stickOn = false;
        } else if (id < 16) {
          if (role[id] == 100) stickOn = false;
          else if (role[id] >= 0) held &= ~BITS[role[id]];
          role[id] = -1;
        }
      }
      invalidate();
      return true;
    }

    @Override protected void onDraw(Canvas c) {
      for (int i = 0; i < 7; i++) {
        boolean on = (held & BITS[i]) != 0;
        fill.setColor(on ? 0x99E8433F : 0x44FFFFFF);
        line.setColor(0xAAFFFFFF);
        float rr = i >= 4 ? radius * 0.8f : radius;
        c.drawCircle(cx[i], cy[i], rr, fill);
        c.drawCircle(cx[i], cy[i], rr, line);
        text.setColor(0xFFFFFFFF);
        text.setTextSize(NAMES[i].length() > 1 ? 11 * getResources().getDisplayMetrics().density : 16 * getResources().getDisplayMetrics().density);
        c.drawText(NAMES[i], cx[i], cy[i] + 6 * getResources().getDisplayMetrics().density, text);
      }
      if (stickOn) {
        fill.setColor(0x33FFFFFF);
        c.drawCircle(stickX0, stickY0, sr, fill);
        fill.setColor(0x88FFFFFF);
        float dx = stickX - stickX0, dy = stickY - stickY0;
        float m = (float) Math.sqrt(dx * dx + dy * dy);
        if (m > sr) { dx = dx / m * sr; dy = dy / m * sr; }
        c.drawCircle(stickX0 + dx, stickY0 + dy, radius * 0.7f, fill);
      }
    }
  }
}
