package com.ast.re4decomp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The network of the Online menu (25.11.2026): a lobby over TCP (player list and chat) and a search for servers on the
 * same Wi-Fi over UDP. No Android classes here, so it can be tested on a PC. Nothing in it touches the game yet: it
 * only connects the players; the game's own state is not sent.
 *
 * Protocol (one UTF-8 line each; the fields of a line are split by a tab):
 *   client -> server: HELLO name | SAY text | IMG hex | PAD b lx ly rx ry l r (the guest's controller) | BYE
 *   server -> client: WELCOME serverName assignedName | FULL | PLAYERS name1 name2 ... | MSG text | IMG from hex
 *                     | FRM hex (a picture of the host's game) | WAIT (the host is loading: stay in the lobby) | START (the host controls Leon: open the game)
 *   (IMG: a picture of at most MAX_IMAGE bytes written as hex text, for GIFs and other images in the chat)
 *   search (UDP, to the port of the lobby): "CE4?" -> "CE4!" serverName tcpPort players
 * Every call that waits for the network (join, search) must run off the main thread; say() and close() may be called
 * from any thread (their writes happen on a thread of their own).
 */
final class OnlineNet {
  static final String FIND = "CE4?", FOUND = "CE4!";
  static final int MAX_PLAYERS = 4, NAME_MAX = 16;
  private static final int CONNECT_MS = 4000;
  /** The largest picture (bytes) that goes through the chat. It travels as one line of hex text. */
  static final int MAX_IMAGE = 250 * 1024;
  /** The most bytes of one picture of the running game (JPEG) that is sent. */
  static final int MAX_FRAME = 200 * 1024;

  /** "PAD\ta\tb\t..." (7 numbers) as numbers; null when it is not valid. */
  /** NET type frame b sx sy cx cy l r hash: ten numbers of the parallel mode's exchange. */
  static String netLine(int[] it) {
    StringBuilder b = new StringBuilder("NET");
    for (int i = 0; i < 10; i++) b.append('\t').append(i < it.length ? it[i] : 0);
    return b.toString();
  }

  static int[] parseNet(String line) {
    String[] f = line.split("\t");
    if (f.length < 11) return null;
    int[] v = new int[10];
    try {
      for (int i = 0; i < 10; i++) v[i] = (int) Long.parseLong(f[i + 1].trim());
    } catch (NumberFormatException e) {
      return null;
    }
    return v;
  }

  static int[] parsePad(String line) {
    String[] f = line.split("\t");
    if (f.length != 8) return null;
    int[] p = new int[7];
    try {
      for (int i = 0; i < 7; i++) p[i] = Integer.parseInt(f[i + 1]);
    } catch (NumberFormatException e) {
      return null;
    }
    return p;
  }

  static String padLine(int[] p) {
    StringBuilder b = new StringBuilder("PAD");
    for (int i = 0; i < 7; i++) b.append('\t').append(i < p.length ? p[i] : 0);
    return b.toString();
  }

  static String toHex(byte[] b) {
    final char[] d = "0123456789abcdef".toCharArray();
    char[] out = new char[b.length * 2];
    for (int i = 0; i < b.length; i++) { out[2 * i] = d[(b[i] >> 4) & 15]; out[2 * i + 1] = d[b[i] & 15]; }
    return new String(out);
  }

  /** The bytes of a hex text, or null when it is not valid or larger than MAX_IMAGE. */
  static byte[] fromHex(String t) {
    if (t == null || t.isEmpty() || (t.length() & 1) != 0 || t.length() / 2 > MAX_IMAGE) return null;
    byte[] b = new byte[t.length() / 2];
    for (int i = 0; i < b.length; i++) {
      int hi = Character.digit(t.charAt(2 * i), 16), lo = Character.digit(t.charAt(2 * i + 1), 16);
      if (hi < 0 || lo < 0) return null;
      b[i] = (byte) (hi * 16 + lo);
    }
    return b;
  }

  /** Called from network threads: post to the main thread before touching views. */
  interface Listener {
    void players(List<String> names);
    void message(String line);
    /** A picture (GIF, PNG, JPEG...) from a player, already checked for size. */
    default void image(String from, byte[] data) {}
    /** The lobby ended (the server closed it, the connection broke, or it was full). */
    void closed(String why);
    /** The host started the game: everybody opens it now. */
    void started();
    /** The host is loading the game; the guests wait in the lobby until the host lets them in (started()). */
    default void waiting() {}
    /** Guest: a picture (JPEG) of the host's running game. */
    default void frame(byte[] jpeg) {}
    /** Host: the controller state of a guest (the 7 numbers of CoreBridge.pad2). */
    default void guestPad(String from, int[] pad) {}
    /** Parallel mode: the host started both games; this is the character of player 2 (pl_type, -1: like player 1). */
    default void play(int character) {}
    /** Guest: the host's life values {life1, max1, life2, max2} for the panel at the top. */
    default void hud(int[] v) {}
    /** Parallel mode: an item of the peer's game (CoreBridge.netPush: type, frame, 6 pad numbers, hash). */
    default void netItem(int[] item) {}
  }

  /** What both sides offer to the screen. */
  interface Session {
    void say(String text);
    /** Sends a picture to everybody; ignored when it is larger than MAX_IMAGE. */
    default void sayImage(byte[] data) {}
    /** The host opens the game for himself; the guests are told to wait (does nothing for a guest). */
    void start();
    /** The host lets the guests in, when he controls Leon: they open the game now (does nothing for a guest). */
    default void release() {}
    /** Host: a picture of the game for every guest (dropped while the last one is still being sent). */
    default void sendFrame(byte[] jpeg) {}
    /** Guest: this device's controller state for the host's game. */
    default void sendPad(int[] pad) {}
    /** Host: whether a guest is in the room. */
    default boolean hasGuests() { return false; }
    /** Parallel mode, host: both games start now (the guest is player 2 with this character). */
    default void play(int character) {}
    /** Parallel mode: an item of this device's game for the peer (CoreBridge.netPoll). */
    default void sendNet(int[] item) {}
    /** Host: the life values for the guests' panel. */
    default void sendHud(int[] v) {}
    void close();
  }

  /** A server found by the search. */
  static final class Found {
    final String name, host;
    final int port, players;
    Found(String name, String host, int port, int players) { this.name = name; this.host = host; this.port = port; this.players = players; }
  }

  private OnlineNet() {}

  /** A name without line breaks and tabs, at most NAME_MAX long; "Jugador" when nothing is left. */
  static String clean(String s, String fallback) {
    String t = s == null ? "" : s.replaceAll("[\\r\\n\\t]", " ").trim();
    if (t.length() > NAME_MAX) t = t.substring(0, NAME_MAX).trim();
    return t.isEmpty() ? fallback : t;
  }

  private static String cleanText(String s) {
    String t = s == null ? "" : s.replaceAll("[\\r\\n\\t]", " ").trim();
    return t.length() > 200 ? t.substring(0, 200) : t;
  }

  private static BufferedReader reader(Socket s) throws IOException {
    return new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
  }

  private static PrintWriter writer(Socket s) throws IOException {
    return new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
  }

  // ---- search -----------------------------------------------------------------------------------------------

  /** Looks for servers on the local network (UDP broadcast on `port`) for `waitMs`. Blocks. */
  static List<Found> search(int port, int waitMs) {
    try {
      return search(port, waitMs, InetAddress.getByName("255.255.255.255"));
    } catch (IOException e) {
      return new ArrayList<>();
    }
  }

  /** The same towards one address (tests use the loopback). */
  static List<Found> search(int port, int waitMs, InetAddress target) {
    List<Found> out = new ArrayList<>();
    try (DatagramSocket sock = new DatagramSocket()) {
      sock.setBroadcast(true);
      byte[] ask = FIND.getBytes(StandardCharsets.UTF_8);
      sock.send(new DatagramPacket(ask, ask.length, target, port));
      long end = System.currentTimeMillis() + waitMs;
      byte[] buf = new byte[512];
      while (true) {
        long left = end - System.currentTimeMillis();
        if (left <= 0) break;
        sock.setSoTimeout((int) left);
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
          sock.receive(p);
        } catch (SocketTimeoutException e) {
          break;
        }
        String[] f = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).split("\t");
        if (f.length < 4 || !FOUND.equals(f[0])) continue;
        try {
          Found s = new Found(f[1], p.getAddress().getHostAddress(), Integer.parseInt(f[2]), Integer.parseInt(f[3]));
          boolean dup = false;
          for (Found o : out) if (o.host.equals(s.host) && o.port == s.port) dup = true;
          if (!dup) out.add(s);
        } catch (NumberFormatException ignored) {
          // a stranger's packet
        }
      }
    } catch (IOException ignored) {
      // no network: an empty list
    }
    return out;
  }

  // ---- server -----------------------------------------------------------------------------------------------

  /** The lobby's host (also a player). */
  static final class Server implements Session {
    private final String serverName, hostPlayer;
    private final Listener listener;
    private final ServerSocket tcp;
    private final DatagramSocket udp;  // null when its port is taken: the lobby still works, only the search misses it
    private final List<Peer> peers = new CopyOnWriteArrayList<>();
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private volatile boolean open = true;

    private final class Peer {
      final Socket sock;
      final PrintWriter out;
      volatile String name;
      Peer(Socket sock) throws IOException { this.sock = sock; this.out = writer(sock); }
      void send(String line) {
        try {
          writes.execute(() -> out.println(line));
        } catch (RuntimeException ignored) {
          // closed meanwhile
        }
      }
    }

    /** Opens the lobby on `port` (TCP) and answers searches on the same port number (UDP). */
    Server(String serverName, String hostPlayer, int port, Listener listener) throws IOException {
      this.serverName = clean(serverName, "Partida");
      this.hostPlayer = clean(hostPlayer, "Jugador");
      this.listener = listener;
      ServerSocket t = new ServerSocket();
      t.setReuseAddress(true);
      t.bind(new InetSocketAddress(port));
      tcp = t;
      DatagramSocket u = null;
      try {
        u = new DatagramSocket(null);
        u.setReuseAddress(true);
        u.bind(new InetSocketAddress(port));
      } catch (IOException e) {
        if (u != null) u.close();
        u = null;
      }
      udp = u;
      thread("online-accept", this::acceptLoop);
      if (udp != null) thread("online-answer", this::answerLoop);
      listener.players(names());
    }

    int port() { return tcp.getLocalPort(); }

    private void thread(String name, Runnable r) {
      Thread t = new Thread(r, name);
      t.setDaemon(true);
      t.start();
    }

    List<String> names() {
      List<String> n = new ArrayList<>();
      n.add(hostPlayer);
      for (Peer p : peers) if (p.name != null) n.add(p.name);
      return n;
    }

    private void answerLoop() {
      byte[] buf = new byte[64];
      while (open) {
        try {
          DatagramPacket p = new DatagramPacket(buf, buf.length);
          udp.receive(p);
          if (!FIND.equals(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8))) continue;
          byte[] reply = (FOUND + "\t" + serverName + "\t" + port() + "\t" + names().size()).getBytes(StandardCharsets.UTF_8);
          udp.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort()));
        } catch (IOException e) {
          if (!open) return;
        }
      }
    }

    private void acceptLoop() {
      while (open) {
        try {
          Socket s = tcp.accept();
          thread("online-peer", () -> serve(s));
        } catch (IOException e) {
          if (!open) return;
        }
      }
    }

    private void serve(Socket s) {
      Peer peer = null;
      try {
        s.setSoTimeout(CONNECT_MS);
        BufferedReader in = reader(s);
        peer = new Peer(s);
        String hello = in.readLine();
        if (hello == null || !hello.startsWith("HELLO\t")) { s.close(); return; }
        if (names().size() >= MAX_PLAYERS) {
          peer.out.println("FULL");
          s.close();
          return;
        }
        String wanted = clean(hello.substring(6), "Jugador"), assigned = wanted;
        for (int n = 2; names().contains(assigned); n++) assigned = clean(wanted, "Jugador") + " (" + n + ")";
        peer.name = assigned;
        s.setSoTimeout(0);
        peers.add(peer);
        peer.send("WELCOME\t" + serverName + "\t" + assigned);
        announce("* " + assigned + " entró");
        sendPlayers();
        String line;
        while (open && (line = in.readLine()) != null) {
          if (line.startsWith("SAY\t")) {
            String text = cleanText(line.substring(4));
            if (!text.isEmpty()) announce(assigned + ": " + text);
          } else if (line.startsWith("PAD\t")) {
            int[] pad = parsePad(line);
            if (pad != null) listener.guestPad(assigned, pad);
          } else if (line.startsWith("NET\t")) {
            int[] it = parseNet(line);
            if (it != null) listener.netItem(it);
          } else if (line.startsWith("IMG\t")) {
            byte[] pic = fromHex(line.substring(4));
            if (pic != null) announceImage(assigned, pic);
          } else if (line.equals("BYE")) {
            break;
          }
        }
      } catch (IOException ignored) {
        // the player's connection broke
      } finally {
        try { s.close(); } catch (IOException ignored) { }
        if (peer != null && peers.remove(peer) && peer.name != null && open) {
          announce("* " + peer.name + " salió");
          sendPlayers();
        }
      }
    }

    /** A line for everybody, the host included. */
    private void announce(String text) {
      for (Peer p : peers) if (p.name != null) p.send("MSG\t" + text);
      listener.message(text);
    }

    private final java.util.concurrent.atomic.AtomicInteger framesQueued = new java.util.concurrent.atomic.AtomicInteger();

    @Override public void sendFrame(byte[] jpeg) {
      if (!open || jpeg == null || jpeg.length == 0 || jpeg.length > MAX_FRAME || framesQueued.get() > 0) return;
      final String line = "FRM\t" + toHex(jpeg);
      for (Peer p : peers) {
        if (p.name == null) continue;
        framesQueued.incrementAndGet();
        try {
          writes.execute(() -> { try { p.out.println(line); } finally { framesQueued.decrementAndGet(); } });
        } catch (RuntimeException e) {
          framesQueued.decrementAndGet();
        }
      }
    }

    @Override public boolean hasGuests() {
      for (Peer p : peers) if (p.name != null) return true;
      return false;
    }

    private void announceImage(String from, byte[] pic) {
      String line = "IMG\t" + from + "\t" + toHex(pic);
      for (Peer p : peers) if (p.name != null) p.send(line);
      listener.image(from, pic);
    }

    @Override public void sayImage(byte[] data) {
      if (open && data != null && data.length > 0 && data.length <= MAX_IMAGE) announceImage(hostPlayer, data);
    }

    private void sendPlayers() {
      List<String> n = names();
      StringBuilder sb = new StringBuilder("PLAYERS");
      for (String s : n) sb.append('\t').append(s);
      for (Peer p : peers) if (p.name != null) p.send(sb.toString());
      listener.players(n);
    }

    /** The host speaks. */
    @Override public void say(String text) {
      String t = cleanText(text);
      if (open && !t.isEmpty()) announce(hostPlayer + ": " + t);
    }

    /** The host starts the game: the guests are told WAIT (they stay in the lobby), the host's own screen opens it. */
    @Override public void start() {
      if (!open) return;
      for (Peer p : peers) if (p.name != null) p.send("WAIT");
      announce("Sala: el host est\u00e1 preparando la partida. Esperad a que os deje entrar.");
      listener.started();
    }

    @Override public void play(int character) {
      if (!open) return;
      for (Peer p : peers) if (p.name != null) p.send("PLAY\t" + character);
      announce("Sala: partida en paralelo, cada uno juega su copia.");
      listener.play(character);
    }

    @Override public void sendNet(int[] item) {
      if (!open || item == null) return;
      final String line = netLine(item);
      for (Peer p : peers) if (p.name != null) p.send(line);
    }

    @Override public void sendHud(int[] v) {
      if (!open || v == null || v.length < 4) return;
      final String line = "HUD\t" + v[0] + " " + v[1] + " " + v[2] + " " + v[3];
      for (Peer p : peers) if (p.name != null) p.send(line);
    }

    /** The host controls Leon now: START to every guest, they open the game. */
    @Override public void release() {
      if (!open) return;
      for (Peer p : peers) if (p.name != null) p.send("START");
      announce("Sala: el host os deja entrar.");
    }

    @Override public void close() {
      if (!open) return;
      open = false;
      try { tcp.close(); } catch (IOException ignored) { }
      if (udp != null) udp.close();
      for (Peer p : peers) try { p.sock.close(); } catch (IOException ignored) { }
      writes.shutdown();
    }
  }

  // ---- client -----------------------------------------------------------------------------------------------

  /** A player in somebody's lobby. */
  static final class Client implements Session {
    private final Socket sock;
    private final PrintWriter out;
    private final Listener listener;
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private volatile boolean open = true;
    /** The server's name and the name this player got (a number is added to a name that is taken). */
    final String serverName, myName;

    private Client(Socket sock, BufferedReader in, PrintWriter out, String serverName, String myName, Listener listener) {
      this.sock = sock; this.out = out; this.listener = listener; this.serverName = serverName; this.myName = myName;
      Thread t = new Thread(() -> readLoop(in), "online-client");
      t.setDaemon(true);
      t.start();
    }

    /** Connects and enters the lobby. Blocks; throws IOException with a message for the player. */
    static Client join(String host, int port, String name, Listener listener) throws IOException {
      Socket s = new Socket();
      try {
        s.connect(new InetSocketAddress(host, port), CONNECT_MS);
        s.setSoTimeout(CONNECT_MS);
        PrintWriter out = writer(s);
        BufferedReader in = reader(s);
        out.println("HELLO\t" + clean(name, "Jugador"));
        String answer = in.readLine();
        if ("FULL".equals(answer)) throw new IOException("La sala está llena");
        if (answer == null || !answer.startsWith("WELCOME\t")) throw new IOException("Ese servidor no responde como una sala de CubeEvil4");
        String[] f = answer.split("\t");
        if (f.length < 3) throw new IOException("Respuesta no válida del servidor");
        s.setSoTimeout(0);
        return new Client(s, in, out, f[1], f[2], listener);
      } catch (SocketTimeoutException e) {
        try { s.close(); } catch (IOException ignored) { }
        throw new IOException("El servidor tardó demasiado en responder");
      } catch (IOException e) {
        try { s.close(); } catch (IOException ignored) { }
        throw e;
      }
    }

    private void readLoop(BufferedReader in) {
      String why = "El servidor cerró la conexión";
      try {
        String line;
        while (open && (line = in.readLine()) != null) {
          if (line.startsWith("PLAYERS")) {
            String[] f = line.split("\t");
            List<String> n = new ArrayList<>();
            for (int i = 1; i < f.length; i++) n.add(f[i]);
            listener.players(n);
          } else if (line.startsWith("MSG\t")) {
            listener.message(line.substring(4));
          } else if (line.startsWith("IMG\t")) {
            String[] f = line.split("\t", 3);
            byte[] pic = f.length == 3 ? fromHex(f[2]) : null;
            if (pic != null) listener.image(f[1], pic);
          } else if (line.startsWith("FRM\t")) {
            byte[] jpg = fromHex(line.substring(4));
            if (jpg != null) listener.frame(jpg);
          } else if (line.startsWith("HUD\t")) {
            String[] f = line.substring(4).trim().split(" ");
            if (f.length >= 4) {
              try {
                listener.hud(new int[] {Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3])});
              } catch (NumberFormatException ignored) { }
            }
          } else if (line.startsWith("NET\t")) {
            int[] it = parseNet(line);
            if (it != null) listener.netItem(it);
          } else if (line.startsWith("PLAY\t")) {
            int c = -1;
            try { c = Integer.parseInt(line.substring(5).trim()); } catch (NumberFormatException ignored) { }
            listener.play(c);
          } else if (line.equals("WAIT")) {
            listener.waiting();
          } else if (line.equals("START")) {
            listener.started();
          }
        }
      } catch (IOException e) {
        if (open) why = "Se perdió la conexión";
      }
      if (open) {
        open = false;
        try { sock.close(); } catch (IOException ignored) { }
        writes.shutdown();
        listener.closed(why);
      }
    }

    @Override public void say(String text) {
      String t = cleanText(text);
      if (!open || t.isEmpty()) return;
      try {
        writes.execute(() -> out.println("SAY\t" + t));
      } catch (RuntimeException ignored) {
        // closed meanwhile
      }
    }

    @Override public void sendNet(int[] item) {
      if (!open || item == null) return;
      final String line = netLine(item);
      try {
        writes.execute(() -> out.println(line));
      } catch (RuntimeException ignored) {
        // closed meanwhile
      }
    }

    @Override public void sendPad(int[] pad) {
      if (!open || pad == null) return;
      final String line = padLine(pad);
      try {
        writes.execute(() -> out.println(line));
      } catch (RuntimeException ignored) {
        // closed meanwhile
      }
    }

    @Override public void sayImage(byte[] data) {
      if (!open || data == null || data.length == 0 || data.length > MAX_IMAGE) return;
      final String line = "IMG\t" + toHex(data);
      try {
        writes.execute(() -> out.println(line));
      } catch (RuntimeException ignored) {
        // closed meanwhile
      }
    }

    @Override public void start() {
      // only the host starts the game
    }

    @Override public void close() {
      if (!open) return;
      open = false;
      try {
        writes.execute(() -> { out.println("BYE"); try { sock.close(); } catch (IOException ignored) { } });
      } catch (RuntimeException ignored) {
        try { sock.close(); } catch (IOException e) { }
      }
      writes.shutdown();
    }
  }
}
