package com.ast.re4decomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** The "Online" menu of the start screen: player name, list of servers on the same Wi-Fi, create a server, join one
 *  directly. Since 25.11.2026 the network works (OnlineNet): a lobby with the player list and a chat, and the host's
 *  "Empezar partida" opens the game for everybody (the room stays while the game runs). The game's own state is not
 *  sent yet. */
final class OnlineMenu {
  private static final String PREFS = "online";
  private static final String KEY_NAME = "name", KEY_SERVER = "serverName", KEY_PORT = "port", KEY_LAST = "lastAddress";
  static final int DEFAULT_PORT = 7777;

  /** The servers found so far (the search runs on "Actualizar lista"). */
  private static final List<OnlineNet.Found> found = new ArrayList<>();

  /** Makes the host's or the guest's side of a lobby; runs off the main thread. */
  private interface Maker {
    OnlineNet.Session make(OnlineNet.Listener listener) throws IOException;
  }

  private OnlineMenu() {}

  private static final Handler UI = new Handler(Looper.getMainLooper());

  /** One lobby this device is in. It outlives its window and the start screen: it ends with "Salir de la sala", when
   *  the server closes, or when the app's process ends. */
  private static final class Room {
    final String title;
    volatile OnlineNet.Session session;
    volatile boolean ended;
    final StringBuilder chat = new StringBuilder();
    /** Every chat entry in order, for the chat window of the game: a text, or a picture (bytes) with its sender. */
    final List<Object[]> items = new ArrayList<>();
    LinearLayout gameChatList;
    ScrollView gameChatScroll;
    AlertDialog gameChatDialog;
    String players = "";
    boolean guestOpen;
    // the screen and views of the window that is open now (null while none is)
    Activity act;
    AlertDialog dialog;
    TextView playersView, chatView;
    ScrollView chatScroll;
    Room(String title, Activity act) { this.title = title; this.act = act; }
  }

  private static volatile Room room;
  /** Given by "Online" on the start screen; "Empezar partida" runs it (the launcher's start of the game). */
  private static volatile Runnable startHook;

  /** This device is in a lobby: the game's menu then does not stop the game (CoreActivity.openMenu). */
  static boolean inRoom() {
    Room r = room;
    return r != null && !r.ended;
  }

  /** The saved player name ("" if none yet). The network part will read it from here. */
  static String playerName(Context c) { return prefs(c).getString(KEY_NAME, ""); }

  private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

  private static int dp(Context c, int v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

  private static TextView label(Activity a, LinearLayout box, String text) {
    TextView t = new TextView(a);
    t.setText(text);
    t.setTextSize(16);
    t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    t.setPadding(0, dp(a, 12), 0, dp(a, 2));
    box.addView(t);
    return t;
  }

  private static Button button(Activity a, LinearLayout box, String text, Runnable action) {
    Button b = new Button(a);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    box.addView(b);
    return b;
  }

  private static LinearLayout form(Activity a) {
    LinearLayout box = new LinearLayout(a);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0);
    return box;
  }

  /** A port between 1024 and 65535, or -1. */
  private static int parsePort(String text) {
    try {
      int n = Integer.parseInt(text.trim());
      return n >= 1024 && n <= 65535 ? n : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** The name typed in the field, saved. Null (with a message) if it is empty. */
  private static String readName(Activity a, EditText field) {
    String n = field.getText().toString().trim();
    if (n.isEmpty()) {
      Toast.makeText(a, "Escribe tu nombre primero", Toast.LENGTH_SHORT).show();
      return null;
    }
    prefs(a).edit().putString(KEY_NAME, n).apply();
    return n;
  }

  /** Opens the Online menu over the given screen: the lobby again when this device is in one. `startGame` starts the
   *  game (the start screen's button) when the host presses "Empezar partida". */
  static void show(Activity a, Runnable startGame) {
    startHook = startGame;
    if (inRoom()) {
      showLobby(a, room);
      return;
    }
    LinearLayout box = form(a);

    label(a, box, "Tu nombre");
    EditText name = new EditText(a);
    name.setSingleLine(true);
    name.setHint("Jugador");
    name.setFilters(new InputFilter[] { new InputFilter.LengthFilter(16) });
    name.setText(playerName(a));
    box.addView(name);

    label(a, box, "Servidores");
    LinearLayout list = new LinearLayout(a);
    list.setOrientation(LinearLayout.VERTICAL);
    box.addView(list);
    renderList(a, list, name);

    button(a, box, "Actualizar lista", () -> refresh(a, list, name));
    button(a, box, "Crear servidor", () -> {
      String n = readName(a, name);
      if (n != null) createServer(a, n);
    });
    button(a, box, "Unirse directo (IP)", () -> {
      if (readName(a, name) != null) joinDirect(a);
    });

    ScrollView scroll = new ScrollView(a);
    scroll.addView(box);
    new AlertDialog.Builder(a).setTitle("Online").setView(scroll).setNegativeButton("Cerrar", null).show();
  }

  /** Draws the servers found, or a note when there are none. */
  private static void renderList(Activity a, LinearLayout list, EditText name) {
    list.removeAllViews();
    if (found.isEmpty()) {
      TextView none = new TextView(a);
      none.setText("No hay servidores a la vista. Crea uno o \u00fanete directo con su IP.");
      none.setPadding(0, dp(a, 6), 0, dp(a, 6));
      list.addView(none);
      return;
    }
    for (OnlineNet.Found s : found) {
      Button row = new Button(a);
      row.setAllCaps(false);
      row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
      row.setText(s.name + "  \u00b7  " + s.host + ":" + s.port + "  \u00b7  " + s.players + "/" + OnlineNet.MAX_PLAYERS);
      row.setOnClickListener(v -> {
        if (readName(a, name) != null) connect(a, s.host, s.port);
      });
      list.addView(row);
    }
  }

  /** Looks for servers on the same network (the default port and the saved one), then draws the list again. */
  private static void refresh(Activity a, LinearLayout list, EditText name) {
    Toast.makeText(a, "Buscando servidores…", Toast.LENGTH_SHORT).show();
    final int saved = prefs(a).getInt(KEY_PORT, DEFAULT_PORT);
    Thread t = new Thread(() -> {
      List<OnlineNet.Found> all = new ArrayList<>(OnlineNet.search(DEFAULT_PORT, 1200));
      if (saved != DEFAULT_PORT) {
        for (OnlineNet.Found f : OnlineNet.search(saved, 1200)) {
          boolean dup = false;
          for (OnlineNet.Found o : all) if (o.host.equals(f.host) && o.port == f.port) dup = true;
          if (!dup) all.add(f);
        }
      }
      a.runOnUiThread(() -> {
        found.clear();
        found.addAll(all);
        renderList(a, list, name);
      });
    }, "online-search");
    t.setDaemon(true);
    t.start();
  }

  /** Closes the window of a lobby, if one is open (the lobby itself stays). */
  private static void closeWindow(Room r) {
    AlertDialog d = r.dialog;
    detach(r);
    if (d != null && d.isShowing()) d.dismiss();
  }

  private static void detach(Room r) {
    r.dialog = null;
    r.playersView = null;
    r.chatView = null;
    r.chatScroll = null;
  }

  /** Leaves the lobby for good ("Salir de la sala"). */
  private static void leave(Room r) {
    r.ended = true;
    if (room == r) room = null;
    OnlineNet.Session s = r.session;
    if (s != null) {
      Thread t = new Thread(s::close, "online-leave");
      t.setDaemon(true);
      t.start();
    }
  }

  /** Enters a lobby: `maker` opens the connection off the main thread; the window appears once it worked, a message
   *  tells why when not. */
  private static void openLobby(Activity a, String title, Maker maker) {
    if (inRoom()) {
      Toast.makeText(a, "Ya est\u00e1s en una sala. Sal de ella primero.", Toast.LENGTH_LONG).show();
      showLobby(a, room);
      return;
    }
    final Room r = new Room(title, a);
    OnlineNet.Listener listener = new OnlineNet.Listener() {
      @Override public void players(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) sb.append("\u2022 ").append(n).append('\n');
        final String text = sb.toString().trim();
        roomNames = new java.util.ArrayList<>(names);
        UI.post(() -> {
          r.players = text;
          if (r.playersView != null) r.playersView.setText(text);
        });
      }

      @Override public void image(String from, byte[] data) {
        UI.post(() -> {
          r.chat.append(from).append(": [imagen]\n");
          r.items.add(new Object[] {from + ":", data});
          if (r.chatView != null) r.chatView.setText(r.chat);
          chatArrived(r, from + " envi\u00f3 una imagen", new Object[] {from + ":", data});
        });
      }

      @Override public void message(String line) {
        UI.post(() -> {
          r.items.add(new Object[] {line, null});
          chatArrived(r, line, r.items.get(r.items.size() - 1));
          r.chat.append(line).append('\n');
          if (r.chatView != null) {
            r.chatView.setText(r.chat);
            r.chatScroll.post(() -> { if (r.chatScroll != null) r.chatScroll.fullScroll(View.FOCUS_DOWN); });
          }
        });
      }

      @Override public void closed(String why) {
        UI.post(() -> {
          r.ended = true;
          if (room == r) room = null;
          closeWindow(r);
          guestInput = false;
          GuestActivity.roomClosed(why);
          if (r.act != null) Toast.makeText(r.act, why, Toast.LENGTH_LONG).show();
        });
      }

      @Override public void waiting() {
        UI.post(() -> {
          r.chat.append("El host est\u00e1 cargando la partida.\n");
          if (r.chatView != null) r.chatView.setText(r.chat);
          if (!r.guestOpen) {
            r.guestOpen = true;
            Activity from = r.act != null ? r.act : a;
            closeWindow(r);
            from.startActivity(new Intent(from, GuestActivity.class));
          }
        });
      }

      @Override public void frame(byte[] jpeg) {
        FrameSink f = frameSink;
        if (f != null) f.frame(jpeg);
      }

      @Override public void guestPad(String from, int[] pad) {
        hostPad(pad);
      }

      @Override public void play(int character) {
        UI.post(() -> {
          lockRole = r.session instanceof OnlineNet.Client ? 1 : 0;
          lockChar = character;
          closeWindow(r);
          Runnable go = startHook;
          if (go != null) go.run();
        });
      }

      @Override public void hud(int[] v) {
        guestHud = v;
      }

      @Override public void netItem(int[] it) {
        if (it != null && it.length >= 10) {
          CoreBridge.netPush(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7], it[8], it[9]);
        }
      }

      @Override public void started() {
        UI.post(() -> {
          if (r.session instanceof OnlineNet.Client) {
            // a guest does not run the game: the host's picture is on his screen, now his controller counts
            GuestActivity.letIn();
            return;
          }
          closeWindow(r);
          Runnable go = startHook;
          if (go != null) go.run();
        });
      }
    };

    Toast.makeText(a, "Conectando\u2026", Toast.LENGTH_SHORT).show();
    Thread t = new Thread(() -> {
      try {
        OnlineNet.Session s = maker.make(listener);
        UI.post(() -> {
          if (r.ended) { s.close(); return; }
          r.session = s;
          room = r;
          if (!r.act.isFinishing() && !r.act.isDestroyed()) showLobby(r.act, r);
        });
      } catch (IOException e) {
        String why = e instanceof BindException ? "Ese puerto ya est\u00e1 en uso. Prueba con otro."
            : e.getMessage() == null ? "No se pudo conectar" : e.getMessage();
        UI.post(() -> Toast.makeText(a, why, Toast.LENGTH_LONG).show());
      }
    }, "online-open");
    t.setDaemon(true);
    t.start();
  }

  /** The lobby window: players, chat, "Enviar", the host's "Empezar partida", "Cerrar ventana" (the room stays) and
   *  "Salir de la sala". */
  private static void showLobby(Activity a, Room r) {
    closeWindow(r);
    r.act = a;
    LinearLayout box = form(a);
    label(a, box, "Jugadores");
    TextView players = new TextView(a);
    players.setTextSize(15);
    players.setText(r.players);
    box.addView(players);
    label(a, box, "Chat");
    TextView chat = new TextView(a);
    chat.setTextSize(14);
    chat.setText(r.chat);
    ScrollView chatScroll = new ScrollView(a);
    chatScroll.addView(chat);
    box.addView(chatScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 160)));
    EditText input = new EditText(a);
    input.setSingleLine(true);
    input.setHint("Escribe un mensaje");
    input.setImeOptions(EditorInfo.IME_ACTION_SEND);
    box.addView(input);
    Runnable send = () -> {
      String text = input.getText().toString().trim();
      OnlineNet.Session s = r.session;
      if (s != null && !text.isEmpty()) {
        s.say(text);
        input.setText("");
      }
    };
    input.setOnEditorActionListener((v, id, ev) -> { send.run(); return true; });
    button(a, box, "Enviar", send);
    if (r.session instanceof OnlineNet.Server) {
      TextView who = new TextView(a);
      who.setText("Personaje del jugador 2:");
      who.setPadding(0, dp(a, 10), 0, 0);
      box.addView(who);
      final android.widget.Spinner pick = new android.widget.Spinner(a);
      final String[] names = {"Igual que el jugador 1", "Leon", "Ashley", "Ada", "Krauser", "HUNK"};
      final int[] types = {-1, 0, 1, 2, 4, 5};
      pick.setAdapter(new android.widget.ArrayAdapter<>(a, android.R.layout.simple_spinner_dropdown_item, names));
      box.addView(pick);
      // the way of the first tests: the guests watch the host's screen until the host has started or loaded the game
      // (the host then lets them in) and then play the second Leon
      button(a, box, "Empezar partida (los demás ven tu pantalla hasta que entres al juego)", () -> {
        OnlineNet.Session s = r.session;
        CoreBridge.setPlayer2Character(types[pick.getSelectedItemPosition()]);
        if (s != null) s.start();
      });
      TextView exp = new TextView(a);
      exp.setText("Experimental (puede no sincronizar):");
      exp.setPadding(0, dp(a, 14), 0, 0);
      box.addView(exp);
      button(a, box, "Partida en paralelo: cada uno juega su copia", () -> {
        OnlineNet.Session s = r.session;
        if (s == null) return;
        if (!s.hasGuests()) {
          Toast.makeText(a, "Todavía no hay otro jugador en la sala", Toast.LENGTH_LONG).show();
          return;
        }
        s.play(types[pick.getSelectedItemPosition()]);
      });
    } else {
      TextView wait = new TextView(a);
      wait.setText("Espera a que el anfitri\u00f3n empiece la partida.");
      wait.setPadding(0, dp(a, 10), 0, 0);
      box.addView(wait);
    }
    ScrollView scroll = new ScrollView(a);
    scroll.addView(box);
    AlertDialog d = new AlertDialog.Builder(a).setTitle(r.title).setView(scroll)
        .setPositiveButton("Cerrar ventana", null)
        .setNegativeButton("Salir de la sala", (x, w) -> leave(r))
        .create();
    r.dialog = d;
    r.playersView = players;
    r.chatView = chat;
    r.chatScroll = chatScroll;
    d.setOnDismissListener(x -> { if (r.dialog == d) detach(r); });
    d.show();
    chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
  }

  /** Create a server: its name and port, saved; then the lobby opens with this player as the host. */
  private static void createServer(Activity a, String player) {
    SharedPreferences pr = prefs(a);
    LinearLayout box = form(a);

    label(a, box, "Nombre del servidor");
    EditText serverName = new EditText(a);
    serverName.setSingleLine(true);
    serverName.setFilters(new InputFilter[] { new InputFilter.LengthFilter(24) });
    serverName.setText(pr.getString(KEY_SERVER, "Partida de " + player));
    box.addView(serverName);

    label(a, box, "Puerto");
    EditText port = new EditText(a);
    port.setSingleLine(true);
    port.setInputType(InputType.TYPE_CLASS_NUMBER);
    port.setText(String.valueOf(pr.getInt(KEY_PORT, DEFAULT_PORT)));
    box.addView(port);

    new AlertDialog.Builder(a).setTitle("Crear servidor").setView(box)
        .setPositiveButton("Crear", (d, w) -> {
          String sn = serverName.getText().toString().trim();
          if (sn.isEmpty()) sn = "Partida de " + player;
          int pn = parsePort(port.getText().toString());
          if (pn < 0) {
            Toast.makeText(a, "Puerto no v\u00e1lido (1024 a 65535)", Toast.LENGTH_LONG).show();
            return;
          }
          pr.edit().putString(KEY_SERVER, sn).putInt(KEY_PORT, pn).apply();
          final String serverTitle = sn;
          final int serverPort = pn;
          openLobby(a, serverTitle + "  \u00b7  puerto " + serverPort,
              l -> new OnlineNet.Server(serverTitle, player, serverPort, l));
        })
        .setNegativeButton(android.R.string.cancel, null).show();
  }

  /** Join directly: an address like 192.168.1.20:7777 (the port is optional). The connection comes in the next step. */
  private static void joinDirect(Activity a) {
    SharedPreferences pr = prefs(a);
    LinearLayout box = form(a);

    label(a, box, "IP y puerto del servidor");
    EditText addr = new EditText(a);
    addr.setSingleLine(true);
    addr.setHint("192.168.1.20:" + DEFAULT_PORT);
    addr.setText(pr.getString(KEY_LAST, ""));
    box.addView(addr);

    new AlertDialog.Builder(a).setTitle("Unirse directo").setView(box)
        .setPositiveButton("Unirse", (d, w) -> {
          String t = addr.getText().toString().trim();
          String host = t;
          int port = DEFAULT_PORT;
          int i = t.lastIndexOf(':');
          if (i >= 0) {
            host = t.substring(0, i).trim();
            port = parsePort(t.substring(i + 1));
          }
          if (host.isEmpty() || port < 0) {
            Toast.makeText(a, "Direcci\u00f3n no v\u00e1lida. Ejemplo: 192.168.1.20:" + DEFAULT_PORT, Toast.LENGTH_LONG).show();
            return;
          }
          pr.edit().putString(KEY_LAST, host + ":" + port).apply();
          connect(a, host, port);
        })
        .setNegativeButton(android.R.string.cancel, null).show();
  }

  /** Joins the lobby at host:port with the saved player name. */
  private static void connect(Activity a, String host, int port) {
    final String player = playerName(a);
    openLobby(a, host + ":" + port, l -> OnlineNet.Client.join(host, port, player, l));
  }

  // ---------------------------------------------------------------------------------------------- chat in the game

  static final int REQUEST_IMAGE = 4711;
  /** The screen of the running game (CoreActivity), where messages appear as a short note and the chat window opens. */
  private static volatile Activity gameAct;

  static void attach(Activity a) { gameAct = a; }

  static void detach(Activity a) {
    if (gameAct == a) {
      Room r = room;
      if (r != null && r.gameChatDialog != null) { r.gameChatDialog.dismiss(); r.gameChatDialog = null; }
      gameAct = null;
    }
  }

  /** A new entry: into the open chat window, else a short note over the game. */
  private static void chatArrived(Room r, String note, Object[] item) {
    if (r.gameChatDialog != null && r.gameChatList != null) {
      addItem(r.gameChatList.getContext(), r.gameChatList, item);
      r.gameChatScroll.post(() -> { if (r.gameChatScroll != null) r.gameChatScroll.fullScroll(View.FOCUS_DOWN); });
      return;
    }
    Activity g = gameAct;
    if (g != null && !g.isFinishing() && !g.isDestroyed()) Toast.makeText(g, note, Toast.LENGTH_SHORT).show();
  }

  private static void addItem(Context c, LinearLayout list, Object[] item) {
    TextView t = new TextView(c);
    t.setText((String) item[0]);
    t.setTextSize(14);
    list.addView(t);
    if (item[1] != null) {
      View v = pictureView(c, (byte[]) item[1]);
      if (v != null) list.addView(v);
    }
  }

  /** A picture as a view; a GIF (or animated WebP) moves on Android 9 and later. Null when it cannot be read. */
  private static View pictureView(Context c, byte[] data) {
    ImageView v = new ImageView(c);
    v.setAdjustViewBounds(true);
    v.setMaxHeight(dp(c, 160));
    v.setMaxWidth(dp(c, 240));
    try {
      if (Build.VERSION.SDK_INT >= 28) {
        Drawable d = Anim.decode(data);
        v.setImageDrawable(d);
        Anim.start(d);
      } else {
        Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length);
        if (b == null) return null;
        v.setImageBitmap(b);
      }
    } catch (Exception | LinkageError e) {
      return null;
    }
    return v;
  }

  /** The Android 9+ part (animated pictures) in a class of its own, so older versions never load it. */
  private static final class Anim {
    static Drawable decode(byte[] data) throws IOException {
      return android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(ByteBuffer.wrap(data)));
    }
    static void start(Drawable d) {
      if (d instanceof android.graphics.drawable.AnimatedImageDrawable) ((android.graphics.drawable.AnimatedImageDrawable) d).start();
    }
  }

  /** The chat window of the running game: messages, pictures, a line to write and "Imagen / GIF". The game goes on. */
  static void showChat(Activity a) {
    final Room r = room;
    if (r == null || r.ended || r.session == null) {
      Toast.makeText(a, "No est\u00e1s en una sala", Toast.LENGTH_SHORT).show();
      return;
    }
    if (r.gameChatDialog != null) r.gameChatDialog.dismiss();
    LinearLayout box = new LinearLayout(a);
    box.setOrientation(LinearLayout.VERTICAL);
    int pad = dp(a, 12);
    box.setPadding(pad, pad, pad, 0);
    final LinearLayout list = new LinearLayout(a);
    list.setOrientation(LinearLayout.VERTICAL);
    final ScrollView scroll = new ScrollView(a);
    scroll.addView(list);
    box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 220)));
    for (Object[] it : new ArrayList<>(r.items)) addItem(a, list, it);
    scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));

    final EditText input = new EditText(a);
    input.setHint("Escribe un mensaje");
    input.setSingleLine(true);
    input.setImeOptions(EditorInfo.IME_ACTION_SEND);
    input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(200)});
    box.addView(input);
    final Runnable send = () -> {
      String t = input.getText().toString().trim();
      if (!t.isEmpty() && r.session != null) r.session.say(t);
      input.setText("");
    };
    input.setOnEditorActionListener((v, id, e) -> { send.run(); return true; });
    LinearLayout row = new LinearLayout(a);
    row.setOrientation(LinearLayout.HORIZONTAL);
    Button pic = new Button(a);
    pic.setText("Imagen / GIF");
    pic.setOnClickListener(v -> {
      Intent i = new Intent(Intent.ACTION_GET_CONTENT);
      i.setType("image/*");
      i.addCategory(Intent.CATEGORY_OPENABLE);
      try {
        a.startActivityForResult(i, REQUEST_IMAGE);
      } catch (android.content.ActivityNotFoundException e) {
        Toast.makeText(a, "No hay selector de archivos", Toast.LENGTH_LONG).show();
      }
    });
    Button go = new Button(a);
    go.setText("Enviar");
    go.setOnClickListener(v -> send.run());
    row.addView(pic, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    row.addView(go, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    box.addView(row);

    AlertDialog d = new AlertDialog.Builder(a).setTitle("Chat").setView(box)
        .setNegativeButton("Cerrar", null).create();
    d.setOnDismissListener(x -> { if (r.gameChatDialog == d) { r.gameChatDialog = null; r.gameChatList = null; r.gameChatScroll = null; } });
    r.gameChatList = list;
    r.gameChatScroll = scroll;
    r.gameChatDialog = d;
    Immersive.show(d);
    // the keyboard (immersive dialogs do not bring it up by themselves)
    if (d.getWindow() != null) {
      d.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
          | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }
    input.requestFocus();
    input.postDelayed(() -> {
      android.view.inputmethod.InputMethodManager im =
          (android.view.inputmethod.InputMethodManager) a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
      if (im != null) im.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
    }, 250);
  }

  /** The picture the player chose (REQUEST_IMAGE): read off the main thread, checked for size, sent to the room. */
  static void sendPicked(Activity a, Uri uri) {
    final Room r = room;
    if (r == null || r.ended || r.session == null || uri == null) return;
    Thread t = new Thread(() -> {
      try (InputStream in = a.getContentResolver().openInputStream(uri)) {
        if (in == null) throw new IOException("sin datos");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
          out.write(buf, 0, n);
          if (out.size() > OnlineNet.MAX_IMAGE) {
            UI.post(() -> Toast.makeText(a, "La imagen es demasiado grande (m\u00e1x. 250 KB)", Toast.LENGTH_LONG).show());
            return;
          }
        }
        OnlineNet.Session s = r.session;
        if (s != null && out.size() > 0) s.sayImage(out.toByteArray());
      } catch (IOException | SecurityException e) {
        UI.post(() -> Toast.makeText(a, "No se pudo leer la imagen", Toast.LENGTH_LONG).show());
      }
    }, "online-image");
    t.setDaemon(true);
    t.start();
  }

  // ----------------------------------------------------------------------- the picture and the controllers of a guest

  /** Guest: gets the pictures of the host's game. */
  interface FrameSink { void frame(byte[] jpeg); }

  private static volatile FrameSink frameSink;
  /** Host: true once "Dejar entrar a los jugadores" was pressed: from then on a guest's controller counts. */
  private static volatile boolean guestInput;
  private static volatile long lastGuestPadMs;
  private static volatile boolean guestPadOn;
  /** Host: set by the game screen while a local controller is player 2's (then a guest's controller is ignored). */
  static volatile boolean localPlayer2;

  static void setFrameSink(FrameSink f) { frameSink = f; }

  private static volatile java.util.List<String> roomNames = new java.util.ArrayList<>();

  /** The players of the room, the host first (player 1), then the guest (player 2). */
  static java.util.List<String> roomNames() { return roomNames; }

  // ----------------------------------------------------------------------- parallel mode (each device runs the game)

  /** -1 off, 0 host, 1 guest: set when the host pressed "Partida en paralelo"; CoreActivity enables the exchange then. */
  static volatile int lockRole = -1;
  /** The character (pl_type) of player 2, -1 like player 1. */
  static volatile int lockChar = -1;
  private static volatile boolean pumpOn;
  private static int lastNetState;

  /** After the core started: the thread that takes this device's items out of the game and sends them to the peer. */
  static void startNetPump() {
    if (lockRole < 0 || pumpOn) return;
    pumpOn = true;
    Thread t = new Thread(() -> {
      while (pumpOn) {
        int[] it = CoreBridge.netPoll(200);
        if (it == null) continue;
        Room r = room;
        OnlineNet.Session s = r == null ? null : r.session;
        if (s != null && !r.ended) s.sendNet(it);
      }
    }, "online-net");
    t.setDaemon(true);
    t.start();
  }

  static void stopNetPump() { pumpOn = false; lockRole = -1; lastNetState = 0; }

  /** About once a second from the game screen: tells when the two games stopped agreeing or one was too late. */
  static void netWatch(Activity a) {
    if (lockRole < 0) return;
    int st = CoreBridge.netState();
    if (st != lastNetState) {
      final int was = lastNetState;
      lastNetState = st;
      if (st == 4) Toast.makeText(a, "Esperando al otro jugador\u2026 (los dos tienen que empezar PARTIDA NUEVA)", Toast.LENGTH_LONG).show();
      if (st == 2) Toast.makeText(a, "El otro jugador tarda demasiado: la partida en paralelo se par\u00f3", Toast.LENGTH_LONG).show();
      if (st == 1 && was == 3) Toast.makeText(a, "Partida resincronizada", Toast.LENGTH_SHORT).show();
      if (st == 3) Toast.makeText(a, "Las dos partidas ya no coinciden (desincronizaci\u00f3n)", Toast.LENGTH_LONG).show();
    }
  }

  /** Whether this device is a guest of a room. */
  static boolean isGuest() {
    Room r = room;
    return r != null && !r.ended && r.session instanceof OnlineNet.Client;
  }

  /** Guest: the controller state to the host. */
  static void sendGuestPad(int[] pad) {
    Room r = room;
    OnlineNet.Session s = r == null ? null : r.session;
    if (s != null && !r.ended) s.sendPad(pad);
  }

  /** The names of the players of the room, as the lobby shows them. */
  static String playersText() {
    Room r = room;
    return r == null ? "" : r.players;
  }

  /** The guest leaves the room (his screen was closed). */
  static void leaveRoom() {
    Room r = room;
    if (r != null) leave(r);
  }

  /** Host: whether the game screen should send pictures now (a guest is in the room). */
  static boolean wantsFrames() {
    Room r = room;
    OnlineNet.Session s = r == null ? null : r.session;
    return lockRole < 0 && s instanceof OnlineNet.Server && !r.ended && s.hasGuests();
  }

  static void sendFrame(byte[] jpeg) {
    Room r = room;
    OnlineNet.Session s = r == null ? null : r.session;
    if (s != null) s.sendFrame(jpeg);
  }

  /** Host: a guest's controller state: it is player 2's, the second Leon (CoreBridge.pad2 / channel 1). */
  static void hostPad(int[] p) {
    if (!guestInput || localPlayer2 || p == null || p.length < 7) return;
    lastGuestPadMs = android.os.SystemClock.uptimeMillis();
    guestPadOn = true;
    CoreBridge.pad2(true, p[0], p[1], p[2], p[3], p[4], p[5], p[6]);
  }

  /** The life values {life1, max1, life2, max2} for the panel at the top: the host's own game, or what the host sent. */
  static volatile int[] guestHud = {1200, 1200, 1200, 1200};

  static int[] hudValues() {
    Room r = room;
    if (r != null && r.session instanceof OnlineNet.Client) return guestHud;
    int[] h = CoreBridge.hud();
    return h != null ? h : guestHud;
  }

  /** Host, a few times a second: the life values go to the guests (their screen only has the picture). */
  static void hudSend() {
    Room r = room;
    if (r == null || r.ended || !(r.session instanceof OnlineNet.Server)) return;
    int[] h = CoreBridge.hud();
    if (h != null) r.session.sendHud(h);
  }

  /** Host, about once a second: a guest who stopped sending (left, lost the connection) lets the second Leon go. */
  static void hostTick() {
    if (guestPadOn && android.os.SystemClock.uptimeMillis() - lastGuestPadMs > 2500) {
      guestPadOn = false;
      CoreBridge.pad2(false, 0, 0, 0, 0, 0, 0, 0);
    }
    Room r = room;
    if ((r == null || r.ended) && guestInput) guestInput = false;
    // the host controls Leon (a second of play): the guests come in by themselves, no button (wish of the project owner, 29.11.2026)
    if (r != null && !r.ended && !guestInput && lockRole < 0 && r.session instanceof OnlineNet.Server && r.session.hasGuests()) {
      int[] h = CoreBridge.hud();
      if (h != null && h.length >= 5 && h[4] > 30) {
        guestInput = true;
        r.session.release();
      }
    }
  }
}
