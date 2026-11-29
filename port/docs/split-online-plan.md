# Zweiter Spieler: Split Screen und Online (Plan, 26.11.2026)

Stand der Untersuchung: Das Spiel kennt einen Spieler. `pPL` (rund 3.600 Zugriffe) und `Key` (228 Lesezugriffe in 27 Dateien)
sind Globale. Gegner zielen mit `pTarget = pPL`. Die Kamera folgt `pPL` (58 Stellen). Inventar, Leben und Waffe liegen in `pG`.
`cPlayer` ist eine `cEm` (Spielfigur-Klasse), `EmMgr.create(0)` baut je nach `pG->pl_type` Leon (0), Ashley (1) oder die
Extra-Figuren (2–5, `PlInitFunc`). Die Figurenwahl ist darum über `pl_type` möglich.

Vorgehen in kleinen Schritten, nach jedem Schritt Build APK (GitHub Actions, Branch `split-experiment`) und Test:

1. **Zweiter Leon bewegt sich** (Patch 0260): Controller auf Kanal 1 → zweiter Leon, `pPL`/`Key` vertauscht in `re4_pl2_move`.
   Kamera folgt noch Spieler 1; Inventar und Leben gemeinsam. Prüfen: erscheint er, läuft er, stürzt das Spiel ab?
2. Gegner jagen den nächsten Spieler (Ziel-Zuweisung `pTarget` an den Stellen, die `pPL` setzen).
3. Kamera und geteilter Bildschirm (zwei Viewports, zweite Kamera).
4. Eigenes Leben/Inventar je Spieler (Teile von `pG` beim Wechsel tauschen).
5. Online: die Positionen/Eingaben der anderen Spieler über `OnlineNet` schicken; entfernte Spieler als zweiter/dritter Leon.
6. Figurenwahl und Name über der Lebensanzeige.

Grenzen: Zwischensequenzen und Ereignisse gehen von einem Spieler aus. Der Kern im eigenen Prozess (IPC) kennt Kanal 1 noch nicht.

## Online v0 "mirror" (28.11.2026)

The game runs only on the host's device. While a guest is in the room, the host sends about 12 JPEG pictures a second of the
running game (CoreActivity.streamTick, PixelCopy of the game surface, OnlineNet `FRM`). The guest's screen (GuestActivity)
shows them and sends its controller (touch pad or gamepad, OnlineNet `PAD`, 7 numbers like CoreBridge.pad2). On the host the
numbers go to channel 1: the guest is player 2, the second Leon of patches 0260..0264. The host presses "Dejar entrar a los
jugadores" (chat window) when he controls Leon; until then the guest only watches ("Cargando..."). No sound for the guest, one
shared camera (the host's). Not done: names and life above the players, character choice, own save of the guest, sound.

## Parallel mode ("no en vivo", 29.11.2026, untested on devices)

Both phones run the game; only controllers cross the network (lockstep). Host = channel 0, guest = channel 1 = the second
Leon (patches 0260..0264) on both devices. `pad.cpp` (`net::` gate in PADRead: input delay 3 frames, waits for the peer's
input, 90 s at the start / 20 s later), JNI `CoreBridge.netEnable/netPush/netPoll/netState`, protocol lines `PLAY\tchar`
and `NET\t<10 numbers>` in `OnlineNet`, `OnlineMenu.lockRole/startNetPump/netWatch`. Every 30 frames `re4_pl2_move` sends a hash
(positions of both players, life): a difference shows "desync". Player 2's character: `CoreBridge.setPlayer2Character`
(pl_type 0 Leon, 1 Ashley, 2 Ada, 4 Krauser, 5 HUNK; swapped around create and move of player 2).
Limits: both must start a NEW game from the boot (card/saves must match), device-specific mods (cheats, aim assist,
random enemies) must be off, the camera and HUD are the first player's, character art in the picker is text only.

### Per-player life and name panel (29.11.2026)
Patch 0260 keeps a life of its own for the second player (swapped into `pG->pl_life/pl_life_max` around `pPL2->move()`,
so damage to the second Leon counts for him). `re4_hud_set/get` -> `re4_core_hud` -> `CoreBridge.hud()`; `HudPanel` draws name
(from the room list) and a heartbeat line by state (FINE/CAUTION/DANGER/DEAD) in the parallel mode. Not done yet: a
camera of its own for each player (the camera is one global module; needs two camera states swapped around the
second player's move and the render), inventory per player, name above the head (needs the world-to-screen projection).

### Own camera (29.11.2026)
Patch 0265 (see whole-program-status.md). Inventory per player and the name above the head are still open.

### Streamed mode polish (29.11.2026)
The host lets the guests in by itself after 30 frames of play (`CoreBridge.hud()[4]`, `OnlineMenu.hostTick`); the "Dejar entrar" button
is gone. Name/life panel (`HudPanel`) at the top of the host's game and of the guest's screen (`HUD` lines host -> guest, 5 per second).
Chat button on the guest's screen; the chat dialog asks for the keyboard. Launcher entrance animation (`MainActivity.playIntro`).
Open (needs the role-swap design, untested ideas): picking up items with player 2 (the scenario task runs in player 1's context),
the item window covering everybody's picture, the action button showing for everybody.
