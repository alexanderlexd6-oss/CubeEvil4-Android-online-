// Controllers (PAD). Channel 0 is a connected controller: the device's
// controller (the app, re4_pad_live) or a test script; channels 1-3 are empty
// (the title screen skips its logos when a second pad answers).
//
// PADRead hands out raw values like the hardware (main stick about +-100,
// C stick about +-90, triggers 0..255); the game's PadRead then calls the
// SDK's own PADClamp (src/lib/Padclamp.c, compiled unchanged): the dead zones
// and the octagon of the original controller.
//
//   RE4_PAD_SCRIPT="START@300 A@400-3000/40"
//     BUTTONS@FRAME            hold for 3 frames from PADRead call FRAME
//     BUTTONS@FROM-TO/EVERY    the same every EVERY frames from FROM to TO
//     BUTTONS: A B X Y Z L R START UP DOWN LEFT RIGHT, joined with '+';
//              STICKUP STICKDOWN STICKLEFT STICKRIGHT push the main stick
//              fully (BUTTONS@FROM-TO/1 holds it the whole time)
//   RE4_PAD_UNTIL_ROOM=1       the script ends when the game loads its first
//                              room (state_trace.cpp)
//   RE4_PAD_ROOM_SCRIPT="START@1500 STICKUP@1700-2400/1"
//                              then this one runs, its frames counted from
//                              that moment
//   RE4_PAD_FREE_SCRIPT="STICKUP@30-330/1"
//                              and this one once the player is free in the
//                              room (no event, no sub screen for 300 frames;
//                              state_trace.cpp), its frames counted from then:
//                              the opening event and the radio call end on
//                              their own, then Leon walks
//
// The game calls PADRead once per frame (pad.cpp PadRead in the main loop).
//
// Embedded in the app (runtime/core_api.cpp), re4_pad_live sets channel 0
// from the device's controller; a running test script still wins.
#include "re4_core.h"
#include "re4_runtime.h"

#include <atomic>
#include <chrono>
#include <deque>
#include <condition_variable>
#include <mutex>
#include <stdlib.h>
#include <string.h>

namespace {

typedef unsigned short u16;
typedef unsigned int u32;
typedef signed char s8;
typedef unsigned char u8;

struct PADStatus {
    u16 button;
    s8 stickX;
    s8 stickY;
    s8 substickX;
    s8 substickY;
    u8 triggerLeft;
    u8 triggerRight;
    u8 analogA;
    u8 analogB;
    s8 err;
};
static_assert(sizeof(PADStatus) == 12, "PADStatus layout");

const s8 kNoController = -1;  // PAD_ERR_NO_CONTROLLER
const u32 kHold = 3;

struct Press {
    u16 buttons;
    s8 stickX, stickY;
    u32 from;
    u32 to;
    u32 every;
};

Press gScript[64];
int gScriptLen;
u32 gFrame;

u16 buttonBit(const char* name, size_t len)
{
    static const struct {
        const char* name;
        u16 bit;
    } kNames[] = {
        { "LEFT", 0x0001 }, { "RIGHT", 0x0002 }, { "DOWN", 0x0004 }, { "UP", 0x0008 },
        { "Z", 0x0010 },    { "R", 0x0020 },     { "L", 0x0040 },    { "A", 0x0100 },
        { "B", 0x0200 },    { "X", 0x0400 },     { "Y", 0x0800 },    { "START", 0x1000 },
    };
    for (const auto& n : kNames) {
        if (strlen(n.name) == len && strncmp(n.name, name, len) == 0) {
            return n.bit;
        }
    }
    re4_log("pad: unknown button \"%.*s\" in RE4_PAD_SCRIPT", (int) len, name);
    return 0;
}

// The main stick from a script name (STICKUP ...): true when it is one.
bool stickName(const char* name, size_t len, Press& p)
{
    static const struct {
        const char* name;
        s8 x, y;
    } kSticks[] = {
        { "STICKUP", 0, 100 }, { "STICKDOWN", 0, -100 }, { "STICKLEFT", -100, 0 }, { "STICKRIGHT", 100, 0 },
    };
    for (const auto& n : kSticks) {
        if (strlen(n.name) == len && strncmp(n.name, name, len) == 0) {
            p.stickX = n.x ? n.x : p.stickX;
            p.stickY = n.y ? n.y : p.stickY;
            return true;
        }
    }
    return false;
}

// Appends the entries of `s`, their frames moved by `offset`.
void parseScript(const char* s, u32 offset = 0)
{
    while (*s && gScriptLen < 64) {
        while (*s == ' ' || *s == ',') {
            s++;
        }
        if (!*s) {
            break;
        }
        Press p = { 0, 0, 0, 0, 0, 0 };
        while (*s && *s != '@') {
            const char* e = s;
            while (*e && *e != '+' && *e != '@') {
                e++;
            }
            if (!stickName(s, (size_t) (e - s), p)) {
                p.buttons |= buttonBit(s, (size_t) (e - s));
            }
            s = *e == '+' ? e + 1 : e;
        }
        if (*s != '@') {
            re4_log("pad: RE4_PAD_SCRIPT entry without @FRAME ignored");
            break;
        }
        char* e;
        p.from = (u32) strtoul(s + 1, &e, 10);
        p.to = p.from;
        if (*e == '-') {
            p.to = (u32) strtoul(e + 1, &e, 10);
            if (*e == '/') {
                p.every = (u32) strtoul(e + 1, &e, 10);
            }
        }
        s = e;
        p.from += offset;
        p.to += offset;
        gScript[gScriptLen++] = p;
    }
    re4_log("pad: test script with %d entries%s", gScriptLen, offset ? " (from the room on)" : "");
}

// The scripted pad of `frame` (buttons and main stick).
Press scriptAt(u32 frame)
{
    Press b = { 0, 0, 0, 0, 0, 0 };
    for (int i = 0; i < gScriptLen; i++) {
        const Press& p = gScript[i];
        if (frame < p.from || frame >= p.to + kHold) {
            continue;
        }
        u32 phase = frame - p.from;
        if (p.every ? phase % p.every < kHold : phase < kHold) {
            b.buttons |= p.buttons;
            b.stickX = p.stickX ? p.stickX : b.stickX;
            b.stickY = p.stickY ? p.stickY : b.stickY;
        }
    }
    return b;
}

}  // namespace

extern "C" {

int PADInit(void)
{
    if (const char* s = getenv("RE4_PAD_SCRIPT")) {
        if (gScriptLen == 0) {
            parseScript(s);
        }
    }
    return 1;
}

int PADReset(u32) { return 1; }
int PADRecalibrate(u32) { return 1; }
void PADSetAnalogMode(u32) {}

// Rumble of channel 0. The game's VibControl (game/pad.cpp) switches the motor
// on and off from frame to frame, weaker levels as pulses, and never calls it
// with the game's vibration option off. PADRead notes each frame's state; the
// app reads the last four frames (re4_core_rumble) and drives the device's
// vibrator from them.
static std::atomic<u32> g_motor;   // PAD_MOTOR_STOP 0, RUMBLE 1, STOP_HARD 2
static std::atomic<u32> g_rumble;  // bits 0-3: on in the last 4 frames, bits 8-31: frames

void PADControlMotor(long chan, u32 cmd)
{
    if (chan == 0) {
        g_motor = cmd;
    }
}

u32 re4_pad_rumble(void)
{
    return g_rumble;
}

// Whether the game shows a menu: runtime/state_trace.cpp (libre4_main) hands its test over when
// the library loads (absent in tools without the game). A weak reference to it from here stayed
// empty on Android: its linker looks only in the libraries this one needs, and the platform layer
// does not need libre4_main (the app loads it on its own; device test 27.10.2026: the own
// controller bindings applied in the options screen too).
static int (*g_menuProbe)(void);

extern "C" void re4_pad_menu_probe(int (*probe)(void))
{
    g_menuProbe = probe;
}

// Whether the scope or the binoculars are up (the C stick zooms there): runtime/wheel_zoom.cpp (libre4_main)
// hands its test over when the library loads, as the menu's above (0.99.12: the rumble word's bit 6, the app then
// keeps the mouse off the C stick).
static int (*g_zoomProbe)(void);

extern "C" void re4_pad_zoom_probe(int (*probe)(void))
{
    g_zoomProbe = probe;
}

// the frame that just ended into the rumble record (PADRead), bit 4 the menu, bit 6 the scope or the
// binoculars (re4_core.h)
static void noteRumble()
{
    static u32 offFrames = 30, starts;
    const u32 before = g_rumble;
    const u32 on = g_motor == 1;
    // bit 4 a menu (the app's button mapping gives way to the device's default there), bit 5 a button
    // prompt (only noted: switching the mapping at prompts made it unusable, device test 27.10.2026)
    const int probe = g_menuProbe ? g_menuProbe() : 0;  // 1 a menu, 2 a button prompt
    const u32 menu = probe == 1 ? 0x10u : probe == 2 ? 0x20u : 0u;
    static u32 menuLines;
    if (menu != (before & 0x30u) && menuLines < 60) {
        menuLines++;
        re4_log("pad: game %s at frame %u", menu == 0x10u ? "menu shown (the app's button mapping: the default)"
                                            : menu ? "button prompt shown" : "menu or prompt closed",
                gFrame);
    }
    const u32 zoom = g_zoomProbe && g_zoomProbe() ? 0x40u : 0u;
    static u32 zoomLines;
    if (zoom != (before & 0x40u) && zoomLines < 60) {
        zoomLines++;
        re4_log("pad: the scope or the binoculars %s at frame %u", zoom ? "up (the app keeps the mouse off the C stick)"
                                                                        : "down", gFrame);
    }
    g_rumble = ((gFrame + 1) << 8) | zoom | menu | (((before << 1) | on) & 0xF);
    if (on && offFrames >= 30 && starts < 16) {
        starts++;
        re4_log("pad: rumble from frame %u", gFrame);
    }
    offFrames = on ? 0 : offFrames + 1;
}

// Per-frame observers, called once per game frame with the frame number: the
// state trace (runtime/state_trace.cpp, re4_set_frame_hook replaces it) and
// the core bridge (runtime/core_api.cpp, re4_add_frame_hook).
static void (*g_frameHook)(unsigned);
static void (*g_moreHooks[16])(unsigned);  // (8 until 29.10.2026: with the automatic QTEs nearly full)

void re4_set_frame_hook(void (*hook)(unsigned))
{
    g_frameHook = hook;
}

void re4_add_frame_hook(void (*hook)(unsigned))
{
    for (auto& h : g_moreHooks) {
        if (h == hook) {
            return;
        }
    }
    for (auto& h : g_moreHooks) {
        if (!h) {
            h = hook;
            return;
        }
    }
    re4_log("pad: no room for another frame hook");
}

// Buttons a frame hook adds to channel 0 for the frame it runs in (re4_pad_add:
// the knife swipe, runtime/knife_swipe.cpp), on top of the controller or script.
static u16 g_add;

void re4_pad_add(u16 buttons)
{
    g_add |= buttons;
}

// The C stick a frame hook sets on channel 0 for the frame it runs in (re4_pad_substick: the mouse wheel's zoom,
// runtime/wheel_zoom.cpp): straight up (y > 0) or down, y as the game sees it after the SDK's PADClamp (src/lib/
// Padclamp.c: 15 off, at most 59 straight), in place of the controller's or the script's C stick.
static bool g_subSet;
static s8 g_subY;

void re4_pad_substick(int y)
{
    if (y > 59) y = 59;
    if (y < -59) y = -59;
    g_subY = (s8) (y > 0 ? y + 15 : y < 0 ? y - 15 : 0);
    g_subSet = true;
}

// The main stick a frame hook adds on channel 0 for the frame it runs in (re4_pad_stick_add: the mouse in the
// binoculars, runtime/wheel_zoom.cpp): x, y as the game sees them after PADClamp (15 off, at most 72, an octagon),
// on top of the controller's or the move keys' stick; alone it reaches the game exactly.
static bool g_stickSet;
static int g_stickX, g_stickY;

void re4_pad_stick_add(int x, int y)
{
    g_stickX = x;
    g_stickY = y;
    g_stickSet = true;
}

// a raw stick value as PADClamp's dead zone leaves it (one axis), and back
static int stickAfterClamp(int raw)
{
    return raw > 15 ? raw - 15 : raw < -15 ? raw + 15 : 0;
}

static s8 stickRaw(int v)
{
    if (v > 72) v = 72;
    if (v < -72) v = -72;
    return (s8) (v > 0 ? v + 15 : v < 0 ? v - 15 : 0);
}

// Live controller (the app): written by its input thread, read by PADRead.
static std::mutex g_liveLock;
static Re4CorePad g_live;
static bool g_hasLive;
// Presses of each button the game has not seen as a press yet (re4_pad_live counts every down). The
// game counts a press where a button is on in a frame and was off in the one before (Key.trg, game/
// pad.cpp). A tap shorter than a game frame (33 ms, longer while the game stutters) still reaches the
// game once; and a new tap while the game still saw the last one held (a fast mash: release and press
// again between two reads) first gets a frame with the button off, so it counts too (r226, the run
// from the statue, report 25.10.2026 by video: "A rapidly" with fast taps, the game saw few presses).
static u8 g_presses[16];
static u16 g_reported;  // buttons the game got at the last read
// How long a press waits for the game's read (the controller lag report, 05.11.2026): from the app's
// call (re4_pad_live) to PADRead, which the game makes once a picture. Every 20 s with presses, one line.
static long long g_pressAt;  // ns of the oldest press the game has not read yet (0: none)
static long long g_waitSum, g_waitMax;
static unsigned g_waits, g_waitReads;

static long long padNowNs()
{
    return (long long) std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch()).count();
}

// Player 2's controller on channel 1 (split screen test, 26.11.2026): the same Re4CorePad, written by the app's input
// thread, read by PADRead. A press shorter than a frame is kept for one read (g_down2), like channel 0's presses.
static std::mutex g_live2Lock;
static Re4CorePad g_live2;
static bool g_hasLive2;
static u16 g_down2;

void re4_pad_live2(const Re4CorePad* pad)
{
    std::lock_guard<std::mutex> lock(g_live2Lock);
    if (pad) {
        g_down2 |= pad->buttons & ~g_live2.buttons;
        g_live2 = *pad;
        g_hasLive2 = true;
    } else {
        g_hasLive2 = false;
        g_down2 = 0;
        g_live2 = Re4CorePad{};
    }
}

// 1 while the app sends a controller on channel 1: the second player test (patch 0260, game/em.cpp re4_pl2_move) makes a
// second Leon then and removes it when the controller goes.

// ---------------------------------------------------------------------------------------------------------------------
// Online play by input exchange ("lockstep", 28.11.2026, the project owner's wish: both devices run the game, only the
// controllers travel). The game is deterministic (fixed random seed, fixed time step, synchronous file reads), so two
// devices that get the same inputs on the same frames show the same game. Channel 0 is always this device's own
// controller (the app's re4_pad_live); once per frame PADRead sends it to the peer, tagged with the frame it counts
// from (now + delay), and takes the peer's input for this frame (waiting for it when it is late). Then the player 1
// slot (channel 0) holds the HOST's input and channel 1 the GUEST's on both devices, so both run the same game with
// the second Leon (patches 0260..0264) as the guest. Items also carry a hash of the game state every 30 frames
// (re4_net_check): a difference is a desync and is logged.
namespace net {
const int kRing = 16;
const int kItemInput = 0, kItemHash = 1;
struct Item {
    int type;
    u32 frame;
    Re4CorePad pad;
    u32 hash;
};
std::mutex lock;
std::condition_variable cvIn, cvOut;
std::deque<Item> out;
bool on;
bool engaged;   // the exchange starts at the first frame of play (re4_net_engage), not at the boot
int role;       // 0 host, 1 guest
u32 delay = 3;
u32 frame;      // PADRead calls since the exchange began
Re4CorePad own[kRing];
Re4CorePad remote[kRing];
u32 remoteFrame[kRing];
bool remoteHave[kRing];
int state;      // 0 off, 1 running, 2 failed (the peer was too late), 3 a desync was seen
u32 hashLocal[8], hashLocalN[8];
const int kSlots = 16;
u32 stVal[kSlots], stFrame[kSlots];
bool stHave[kSlots];
}  // namespace net

extern "C" void re4_net_enable(int role, int delay)
{
    std::lock_guard<std::mutex> l(net::lock);
    net::on = true;
    net::engaged = false;
    net::role = role ? 1 : 0;
    net::delay = delay < 1 ? 1 : (delay > 8 ? 8 : (u32) delay);
    net::frame = 0;
    net::out.clear();
    memset(net::own, 0, sizeof(net::own));
    memset(net::remote, 0, sizeof(net::remote));
    memset(net::remoteHave, 0, sizeof(net::remoteHave));
    memset(net::hashLocalN, 0, sizeof(net::hashLocalN));
    net::state = 1;
    re4_log("net: lockstep on, %s, input delay %u frames", net::role ? "guest" : "host", net::delay);
}

extern "C" int re4_net_role(void) { return net::on ? net::role : -1; }
static int g_hud[5];
extern "C" void re4_hud_set(int a, int b, int c, int d) { g_hud[0] = a; g_hud[1] = b; g_hud[2] = c; g_hud[3] = d; }
extern "C" void re4_hud_play(void) { g_hud[4]++; }  // frames of play so far (the host lets the guests in by itself)
extern "C" void re4_hud_get(int* o) { for (int i = 0; i < 5; i++) o[i] = g_hud[i]; }
static int g_pl2Char = -1;
extern "C" void re4_pl2_set_char(int t) { g_pl2Char = t; }
extern "C" int re4_pl2_char(void) { return g_pl2Char; }

// From the game, at the first frame of play (patch 0260): both devices start the exchange at the same game frame, so
// the boot, the title and the card checks (which take a different time on each device) do not count.
extern "C" int re4_net_engage(void)
{
    std::lock_guard<std::mutex> l(net::lock);
    if (!net::on || net::engaged) {
        return 0;
    }
    net::engaged = true;
    net::frame = 0;
    net::out.clear();
    memset(net::own, 0, sizeof(net::own));
    memset(net::remote, 0, sizeof(net::remote));
    memset(net::remoteHave, 0, sizeof(net::remoteHave));
    memset(net::hashLocalN, 0, sizeof(net::hashLocalN));
    memset(net::stHave, 0, sizeof(net::stHave));
    net::state = 1;
    re4_log("net: the exchange starts with the first frame of play");
    return 1;
}

extern "C" void re4_net_disable(void)
{
    std::lock_guard<std::mutex> l(net::lock);
    net::on = false;
    net::state = 0;
    net::cvIn.notify_all();
}

extern "C" int re4_net_active(void)
{
    return net::on ? 1 : 0;
}

extern "C" int re4_net_state(void)
{
    return net::state;
}

// from the app's network thread: an item of the peer
extern "C" void re4_net_push(int type, unsigned frame, const Re4CorePad* pad, unsigned hash)
{
    std::lock_guard<std::mutex> l(net::lock);
    if (!net::on) {
        return;
    }
    if (type == net::kItemInput && pad) {
        const int i = frame % net::kRing;
        net::remote[i] = *pad;
        net::remoteFrame[i] = frame;
        net::remoteHave[i] = true;
        net::cvIn.notify_all();
    } else if (type == 2 && pad) {  // a piece of the host's state for the resync (slot in pad->buttons)
        const int slot = pad->buttons;
        if (slot >= 0 && slot < net::kSlots) {
            net::stVal[slot] = hash;
            net::stFrame[slot] = frame;
            net::stHave[slot] = true;
            net::cvIn.notify_all();
        }
    } else if (type == net::kItemHash) {
        const int i = (frame / 30) % 8;
        if (net::hashLocalN[i] == frame) {
            if (net::hashLocal[i] != hash && net::state != 3) {
                net::state = 3;
                re4_log("net: DESYNC at check %u (own %08x, peer %08x)", frame, net::hashLocal[i], hash);
            }
            if (net::hashLocal[i] == hash && net::state == 3) {
                net::state = 1;
                re4_log("net: in sync again");
            }
            net::hashLocalN[i] = 0;
        } else {
            net::hashLocal[i] = hash;       // the peer was first: wait for ours
            net::hashLocalN[i] = frame | 0x80000000u;
        }
    }
}

// from the app's sender thread: the next item for the peer (1), or nothing after waitMs (0)
extern "C" int re4_net_poll(int* type, unsigned* frame, Re4CorePad* pad, unsigned* hash, int waitMs)
{
    std::unique_lock<std::mutex> l(net::lock);
    if (net::out.empty()) {
        net::cvOut.wait_for(l, std::chrono::milliseconds(waitMs));
    }
    if (net::out.empty()) {
        return 0;
    }
    const net::Item it = net::out.front();
    net::out.pop_front();
    *type = it.type;
    *frame = it.frame;
    *pad = it.pad;
    *hash = it.hash;
    return 1;
}

// host, from the game (patch 0260, re4_resync): `count` values of the state at game frame n, to the guest
extern "C" void re4_net_state_send(unsigned n, const unsigned* v, int count)
{
    std::lock_guard<std::mutex> l(net::lock);
    if (!net::on) {
        return;
    }
    for (int i = 0; i < count; i++) {
        Re4CorePad p{};
        p.buttons = (u16) i;
        net::out.push_back({2, n, p, v[i]});
    }
    net::cvOut.notify_all();
}

// guest, from the game: waits (up to ms) for the host's state of game frame n; 1 = v[0..count) filled
extern "C" int re4_net_state_wait(unsigned n, unsigned* v, int count, int ms)
{
    std::unique_lock<std::mutex> l(net::lock);
    auto all = [&] {
        for (int i = 0; i < count; i++) {
            if (!net::stHave[i] || net::stFrame[i] != n) {
                return false;
            }
        }
        return true;
    };
    if (!net::cvIn.wait_for(l, std::chrono::milliseconds(ms), [&] { return !net::on || all(); }) || !net::on) {
        return 0;
    }
    for (int i = 0; i < count; i++) {
        v[i] = net::stVal[i];
        net::stHave[i] = false;
    }
    return 1;
}

// from the game (patch 0260, re4_pl2_move): a hash of the state every 30 game frames, compared with the peer's
extern "C" void re4_net_check(unsigned n, unsigned hash)
{
    std::lock_guard<std::mutex> l(net::lock);
    if (!net::on) {
        return;
    }
    const int i = (n / 30) % 8;
    if (net::hashLocalN[i] == (n | 0x80000000u)) {
        if (net::hashLocal[i] != hash && net::state != 3) {
            net::state = 3;
            re4_log("net: DESYNC at check %u (own %08x, peer %08x)", n, hash, net::hashLocal[i]);
        }
        if (net::hashLocal[i] == hash && net::state == 3) {
            net::state = 1;
            re4_log("net: in sync again");
        }
        net::hashLocalN[i] = 0;
    } else {
        net::hashLocal[i] = hash;
        net::hashLocalN[i] = n;
    }
    net::out.push_back({net::kItemHash, n, Re4CorePad{}, hash});
    net::cvOut.notify_all();
}

static void padFrom(const Re4CorePad& c, PADStatus& s)
{
    s.err = 0;
    s.button = c.buttons;
    s.stickX = c.stickX;
    s.stickY = c.stickY;
    s.substickX = c.substickX;
    s.substickY = c.substickY;
    s.triggerLeft = c.triggerL;
    s.triggerRight = c.triggerR;
    s.analogA = (c.buttons & 0x0100) ? 0xFF : 0;
    s.analogB = (c.buttons & 0x0200) ? 0xFF : 0;
}

// the exchange of one frame (PADRead, game thread): channel 0 is this device's input now, afterwards channel 0 the
// host's and channel 1 the guest's, the same on both devices
static void netGate(PADStatus* status)
{
    std::unique_lock<std::mutex> l(net::lock);
    if (!net::engaged) {
        return;
    }
    const u32 f = net::frame++;
    const u32 D = net::delay;
    Re4CorePad now;
    now.buttons = status[0].button;
    now.stickX = status[0].stickX;
    now.stickY = status[0].stickY;
    now.substickX = status[0].substickX;
    now.substickY = status[0].substickY;
    now.triggerL = status[0].triggerLeft;
    now.triggerR = status[0].triggerRight;
    Re4CorePad mine{}, theirs{};
    if (f >= D) {
        mine = net::own[f % net::kRing];
    }
    net::own[(f + D) % net::kRing] = now;
    net::out.push_back({net::kItemInput, f + D, now, 0});
    net::cvOut.notify_all();
    if (f >= D) {
        const int i = f % net::kRing;
        if (net::state != 2) {
            if (f < 120) {
                net::state = 4;  // waiting for the other player to come in
            }
            const bool got = net::cvIn.wait_for(l, std::chrono::seconds(f < 120 ? 90 : 20), [&] {
                return !net::on || (net::remoteHave[i] && net::remoteFrame[i] == f);
            });
            if (net::state == 4) {
                net::state = 1;
            }
            if (!got) {
                net::state = 2;
                re4_log("net: the peer's input for frame %u did not come in time, the exchange stops", f);
            }
        }
        if (net::remoteHave[i] && net::remoteFrame[i] == f) {
            theirs = net::remote[i];
            net::remoteHave[i] = false;
        }
    }
    const Re4CorePad& host = net::role ? theirs : mine;
    const Re4CorePad& guest = net::role ? mine : theirs;
    padFrom(host, status[0]);
    padFrom(guest, status[1]);
}

extern "C" int re4_pad2_connected(void)
{
    std::lock_guard<std::mutex> lock(g_live2Lock);
    return (g_hasLive2 || (net::on && net::engaged)) ? 1 : 0;
}

void re4_pad_live(const Re4CorePad* pad)
{
    std::lock_guard<std::mutex> lock(g_liveLock);
    if (pad) {
        const u16 down = pad->buttons & ~g_live.buttons;
        if (down && !g_pressAt) {
            g_pressAt = padNowNs();
        }
        for (int i = 0; i < 16; i++) {
            if ((down >> i & 1) && g_presses[i] < 4) {
                g_presses[i]++;
            }
        }
        g_live = *pad;
        g_hasLive = true;
    } else {
        g_hasLive = false;
    }
}

// Ends the test script (state_trace.cpp: RE4_PAD_UNTIL_ROOM).
void re4_pad_script_stop(void)
{
    if (gScriptLen) {
        re4_log("pad: test script ends at frame %u", gFrame);
        gScriptLen = 0;
        if (const char* room = getenv("RE4_PAD_ROOM_SCRIPT")) {
            parseScript(room, gFrame);
        }
    }
}

// The player is free in the room (state_trace.cpp): RE4_PAD_FREE_SCRIPT starts,
// replacing what is left of the room script.
void re4_pad_script_free(void)
{
    const char* free = getenv("RE4_PAD_FREE_SCRIPT");
    if (free && *free) {
        gScriptLen = 0;
        parseScript(free, gFrame);
    }
}

u32 PADRead(PADStatus* status)
{
    noteRumble();
    if (g_frameHook) {
        g_frameHook(gFrame);
    }
    for (auto h : g_moreHooks) {
        if (h) {
            h(gFrame);
        }
    }
    memset(status, 0, 4 * sizeof(PADStatus));
    const Press scripted = scriptAt(gFrame);
    status[0].button = scripted.buttons;
    status[0].stickX = scripted.stickX;
    status[0].stickY = scripted.stickY;
    // like a real pad: a trigger that clicks is pressed all the way, A and B
    // are full when pressed (game/pad.cpp takes the click or any trigger value)
    status[0].triggerRight = (scripted.buttons & 0x0020) ? 0xFF : 0;
    status[0].triggerLeft = (scripted.buttons & 0x0040) ? 0xFF : 0;
    status[0].analogA = (scripted.buttons & 0x0100) ? 0xFF : 0;
    status[0].analogB = (scripted.buttons & 0x0200) ? 0xFF : 0;
    if (!gScriptLen) {
        std::lock_guard<std::mutex> lock(g_liveLock);
        if (g_pressAt) {
            const long long w = padNowNs() - g_pressAt;
            g_waitSum += w;
            g_waitMax = w > g_waitMax ? w : g_waitMax;
            g_waits++;
            g_pressAt = 0;
        }
        if (++g_waitReads >= 600 && g_waits) {
            re4_log("pad: a press waited %.1f ms on average for the game's read (at most %.1f ms, %u presses; the "
                    "game reads once a picture)", g_waitSum / 1e6 / g_waits, g_waitMax / 1e6, g_waits);
            g_waitSum = g_waitMax = 0;
            g_waits = g_waitReads = 0;
        }
        if (g_hasLive) {
            u16 buttons = g_live.buttons, released = 0;
            for (int i = 0; i < 16; i++) {
                const u16 bit = (u16) (1u << i);
                if (!g_presses[i]) {
                    continue;
                }
                if (g_reported & bit) {
                    buttons &= ~bit;  // held at the last read: off for one frame, the press next frame
                    released |= bit;
                } else {
                    buttons |= bit;
                    g_presses[i]--;
                }
            }
            status[0].button = buttons;
            status[0].stickX = g_live.stickX;
            status[0].stickY = g_live.stickY;
            status[0].substickX = g_live.substickX;
            status[0].substickY = g_live.substickY;
            // a trigger counts as pressed by its value too (game/pad.cpp): off with its button
            status[0].triggerLeft = (released & 0x0040) ? 0 : g_live.triggerL;
            status[0].triggerRight = (released & 0x0020) ? 0 : g_live.triggerR;
            // analog A/B like a real pad: full when pressed
            status[0].analogA = (status[0].button & 0x0100) ? 0xFF : 0;
            status[0].analogB = (status[0].button & 0x0200) ? 0xFF : 0;
        }
    }
    if (g_subSet) {
        status[0].substickX = 0;
        status[0].substickY = g_subY;
        g_subSet = false;
    }
    if (g_stickSet) {
        status[0].stickX = stickRaw(stickAfterClamp(status[0].stickX) + g_stickX);
        status[0].stickY = stickRaw(stickAfterClamp(status[0].stickY) + g_stickY);
        g_stickSet = false;
    }
    if (g_add) {
        status[0].button |= g_add;
        if (g_add & 0x0040) {
            status[0].triggerLeft = 0xFF;
        }
        if (g_add & 0x0020) {
            status[0].triggerRight = 0xFF;
        }
        if (g_add & 0x0100) {
            status[0].analogA = 0xFF;
        }
        g_add = 0;
    }
    g_reported = status[0].button;
    // every change of the buttons (scripted or from the device)
    static u16 lastButtons;
    if (status[0].button != lastButtons && status[0].button) {
        re4_log("pad: frame %u buttons 0x%04x", gFrame, status[0].button);
    }
    lastButtons = status[0].button;
    {
        // channel 1: player 2's controller when the app sends one, else no controller (as a real console without it)
        std::lock_guard<std::mutex> lock(g_live2Lock);
        if (g_hasLive2) {
            const u16 buttons = g_live2.buttons | g_down2;
            g_down2 = 0;
            status[1].err = 0;
            status[1].button = buttons;
            status[1].stickX = g_live2.stickX;
            status[1].stickY = g_live2.stickY;
            status[1].substickX = g_live2.substickX;
            status[1].substickY = g_live2.substickY;
            status[1].triggerLeft = g_live2.triggerL;
            status[1].triggerRight = g_live2.triggerR;
            status[1].analogA = (buttons & 0x0100) ? 0xFF : 0;
            status[1].analogB = (buttons & 0x0200) ? 0xFF : 0;
        } else {
            status[1].err = kNoController;
        }
    }
    for (int i = 2; i < 4; i++) {
        status[i].err = kNoController;
    }
    if (net::on) {
        netGate(status);
    }
    gFrame++;
    return 0;
}

}  // extern "C"
