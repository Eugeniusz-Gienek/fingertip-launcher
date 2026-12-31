#!/usr/bin/env python3
"""Drives the launcher on a real Android (the emulator in CI, or any phone with adb).

What's tested is the APK as people get it, from the outside: the adb command from the README, taps,
and what the screen then says. Usage:

    device-test.py fingertip-launcher.apk [--shizuku shizuku.apk] [--only live,cost] [--out folder] [--log-pictures]

It uninstalls the launcher at the end, so better not on the phone you live with.
"""
import argparse
import base64
import http.server
import io
import json
import os
import re
import sqlite3
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

PKG = "io.github.eugeniusz_gienek.fingertip"
COMMAND = f"CLASSPATH=$(pm path {PKG} | cut -d: -f2) app_process / {PKG}.monitor.Helper"
SHIZUKU = "moe.shizuku.privileged.api"

# A page that never stops computing, and one that plays a (nearly silent) tone, in Chrome. Web content runs
# in an isolated process, so this also shows whether such a process is blamed on the right app.
BURNER = "com.android.chrome"
BURNER_NAME = "Chrome"
PORT = 8099

args = argparse.ArgumentParser()
args.add_argument("apk")
args.add_argument("--shizuku")
args.add_argument("--out", default="device-test")
args.add_argument("--only", default="", help="just these parts: screen, cost, live, battery, sleep, manage, shizuku, tablet (separated by commas)")
args.add_argument("--log-pictures", action="store_true", help="print the screenshots into the log (base64)")
args = args.parse_args()
os.makedirs(args.out, exist_ok=True)
failed = []


def want(part):
    return not args.only or part in args.only.split(",")


def adb(*a, timeout=60):
    r = subprocess.run(["adb", *a], capture_output=True, text=True, timeout=timeout)
    return (r.stdout + r.stderr).strip()


def sh(command, timeout=60):
    return adb("shell", command, timeout=timeout)


def ok(what, good, detail=""):
    print(("  ok    " if good else "  FAIL  ") + what + (f"  [{detail}]" if detail else ""), flush=True)
    if not good:
        failed.append(what)
    return good


def wait_for(what, test, seconds=20):
    end = time.time() + seconds
    while time.time() < end:
        value = test()
        if value:
            return value
        time.sleep(1)
    print(f"  (waited {seconds} s for {what})", flush=True)
    return None


def tone():
    """Thirty seconds of a very quiet hum, as a WAV file."""
    import math
    import struct
    rate = 8000
    data = b"".join(struct.pack("<h", int(300 * math.sin(i / 6))) for i in range(rate * 30))
    return b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) + b"data" + struct.pack("<I", len(data)) + data


PAGES = {
    "/busy": ("text/html", b"<title>busy</title><h1>busy</h1><script>setTimeout(function(){for(;;){}},500)</script>"),
    "/still": ("text/html", b"<title>still</title><h1>nothing happens here</h1>"),
    "/hum": ("text/html", b"<title>hum</title><h1>hum</h1><audio src=/hum.wav autoplay loop controls></audio>"),
    "/hum.wav": ("audio/wav", tone()),
}


class Pages(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        kind, body = PAGES.get(self.path, ("text/plain", b""))
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


threading.Thread(target=http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Pages).serve_forever, daemon=True).start()


def browse(page):
    adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}")
    print("  " + sh(f"am start -a android.intent.action.VIEW -d http://localhost:{PORT}/{page} -p {BURNER}").replace("\n", " "))


def end_launcher():
    """Its process just ends, as when memory runs out. (A crash would make Android ask for a home app again.)"""
    sh(f"su 0 kill -9 $(pidof {PKG})")
    time.sleep(1)


def helper_pid():
    return sh("pidof fingertip_helper")


def log():
    return sh("logcat -d -s FingertipHelper:V")


def home():
    sh("input keyevent HOME")
    time.sleep(2)


# ---------------------------------------------------------------- looking at the screen

def screen():
    """[(text, x, y)] of everything with text on the screen, top to bottom."""
    for _ in range(6):
        out = sh("uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml; rm -f /sdcard/ui.xml", timeout=90)
        if "<hierarchy" in out:
            break
        time.sleep(1)
    else:
        return []
    found = []
    for n in ET.fromstring(out[out.index("<?xml"):out.rindex(">") + 1]).iter("node"):
        text = n.get("text") or n.get("content-desc")
        box = [int(v) for v in re.findall(r"\d+", n.get("bounds", ""))]
        if text and len(box) == 4:
            found.append((text, (box[0] + box[2]) // 2, (box[1] + box[3]) // 2))
    return found


def texts_of(items):
    return [t for t, _, _ in items]


def tap(text, exact=True, seconds=15):
    def find():
        for t, x, y in screen():
            if (t.lower() == text.lower()) if exact else (text.lower() in t.lower()):
                return x, y
    at = wait_for(f'"{text}" on the screen', find, seconds)
    if not at:
        print("  on the screen: " + " | ".join(t for t, _, _ in screen()))
        return False
    sh(f"input tap {at[0]} {at[1]}")
    time.sleep(1.5)
    return True


def open_row(title, then, tries=4):
    """Taps a row of the list and makes sure it's the right page: rows may change places in between."""
    for _ in range(tries):
        if tap(title) and shows(then, 5):
            return True
        if any(t == "Back" for t, _, _ in screen()):
            sh("input keyevent BACK")
        time.sleep(2)
    return False


def shows(text, seconds=15):
    found = wait_for(f'"{text}"', lambda: next((t for t, _, _ in screen() if text.lower() in t.lower()), None), seconds)
    if not found and seconds >= 10:
        print("  on the screen: " + " | ".join(t for t, _, _ in screen())[:600])
    return found


def picture(name, top=None):
    """[top]: only that many pixels from the top, but at full size (the status bar is tiny)."""
    png = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout
    with open(f"{args.out}/{name}.png", "wb") as f:
        f.write(png)
    if args.log_pictures:
        from PIL import Image
        im = Image.open(io.BytesIO(png)).convert("RGB")
        wide = 540 if im.height > im.width else 1000
        im = im.crop((0, 0, im.width, top)) if top else im.resize((wide, im.height * wide // im.width))
        b = io.BytesIO()
        im.save(b, "JPEG", quality=72)
        text = base64.b64encode(b.getvalue()).decode()
        for i in range(0, len(text), 4000):
            print(f"PICTURE {name} {text[i:i + 4000]}")
        sys.stdout.flush()


def record_trouble():
    """What went wrong with the launcher's battery record so far, as it says itself."""
    return re.findall(r"W FingertipBattery: ((?!\s*at ).*)", sh("logcat -d -s FingertipBattery").replace("\tat ", " at "))


def use_record(*how):
    """
    Puts a made-up battery record in place of the launcher's. Android starts a home app again as soon as it's
    stopped, so everything lies ready before, and the swap itself takes a moment only: a launcher that has the
    old file open would keep it, and couldn't write anymore.
    """
    data = f"/data/data/{PKG}/databases"
    seed = os.path.join(os.path.dirname(os.path.abspath(__file__)), "make-battery-record.py")
    subprocess.run([sys.executable, seed, f"{args.out}/battery.db", *how], check=True)
    adb("push", f"{args.out}/battery.db", "/data/local/tmp/battery.db")
    before = len(record_trouble())
    sh(f"su 0 sh -c 'cp /data/local/tmp/battery.db {data}/ready.db; chown $(stat -c %U:%G {data}) {data}/ready.db; "
       f"restorecon {data}/ready.db; rm /data/local/tmp/battery.db; "
       f"am force-stop {PKG}; rm -f {data}/battery.db*; mv {data}/ready.db {data}/battery.db'")
    time.sleep(3)
    trouble = record_trouble()[before:]
    ok("the launcher takes over the made-up record", not trouble, " | ".join(trouble)[:600])


def open_monitor(tries=3):
    for _ in range(tries):
        home()
        sh("input swipe 540 1750 540 1750 900")
        time.sleep(1)
        if tap("What's running"):
            return True
        time.sleep(5)  # still busy with the installation, say
    return False


def swipe_up():
    sh("input swipe 540 1900 540 700 500")
    time.sleep(1.5)


def cpu_of(*names):
    """CPU ticks so far of each of these processes."""
    out = {}
    for n in names:
        pid = sh(f"pidof {n}").split()
        f = sh(f"cat /proc/{pid[0]}/stat").rsplit(")", 1)[-1].split() if pid else []
        out[n] = int(f[11]) + int(f[12]) if f else 0
    return out


def front():
    """What's on the screen, as Android puts it."""
    return sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -1").strip()


def posted(number):
    """Is that notification of ours up? 1: the live one, 2: the battery's."""
    return bool(sh(f"dumpsys notification | grep 'NotificationRecord(' | grep 'pkg={PKG} ' | grep ' id={number} '"))


def live_on():
    return posted(1)


def notice(number):
    """Title, text and long text of that notification, from Android's own list. The battery's counts the
    time in its header, and with something ticking on the screen uiautomator never gets to look at it."""
    for block in sh("dumpsys notification --noredact").split("NotificationRecord(")[1:]:
        if f"pkg={PKG} " in block and f" id={number} " in block:
            def extra(name):
                m = re.search(r"android\." + name + r"=\w+ \((.*?)\)\n\s+(?:android\.|\})", block, re.S)
                return m.group(1) if m else ""
            key = re.search(r"groupKey=(\S+)", block)
            return extra("title"), extra("text"), extra("bigText"), key.group(1) if key else ""
    return "", "", "", ""


def cost(seconds=60):
    """What the whole thing takes, in % of one core: the launcher, its helper, and Android showing it."""
    who = (PKG, "fingertip_helper", "com.android.systemui", "system_server")
    a = cpu_of(*who)
    time.sleep(seconds)
    b = cpu_of(*who)
    return {n: (b[n] - a[n]) / seconds for n in who}


def shade():
    """Pulls the notifications down and unfolds ours. Returns the texts."""
    sh("cmd statusbar expand-notifications")
    time.sleep(2)
    return screen()


def unfold(begins="CPU ", what="Expand"):
    """Opens the notification with that text in it (or closes it: [what] "Collapse")."""
    items = screen()
    ours = next((y for t, _, y in items if t.startswith(begins)), None)
    arrows = [(abs(y - ours), x, y) for t, x, y in items if t == what] if ours else []
    if arrows:
        sh("input tap %d %d" % min(arrows)[1:])
        time.sleep(2)


# ---------------------------------------------------------------- the test

print("== install and make it the home app")
print(adb("install", "-r", args.apk, timeout=180))
sh(f"cmd package set-home-activity {PKG}/.MainActivity")
sh("settings put system screen_off_timeout 1800000")
# Chrome without its welcome pages, and with sound without a tap.
sh("echo '_ --disable-fre --no-default-browser-check --no-first-run --autoplay-policy=no-user-gesture-required' > /data/local/tmp/chrome-command-line")
sh(f"am set-debug-app --persistent {BURNER}; pm grant {BURNER} android.permission.POST_NOTIFICATIONS")
home()
time.sleep(3)

print("== without the helper")
ok("the menu opens it", open_monitor())
time.sleep(3)
texts = [t for t, _, _ in screen()]
print("  " + " | ".join(texts))
ok("RAM is shown", any(re.match(r"RAM [\d.,]+.+ / ", t) for t in texts))
ok("it explains the helper", any("need the helper" in t for t in texts))
picture("1-no-helper")
tap("Start it from a computer")
command = next((t for t, _, _ in screen() if t.startswith("adb shell")), "")
ok("the command on the screen is the one tested here", command == f"adb shell '{COMMAND}'", command)
picture("2-command")
sh("input keyevent BACK")

print("== the adb command")
print(sh(COMMAND, timeout=90))
pid = helper_pid()
ok("the helper runs", bool(pid), pid)
ok("the open screen notices", bool(shows("CPU, last 5 minutes")))

if want("screen"):
    print("== a web page goes wild (the emulator is charging, by the way: " + sh("dumpsys battery | grep 'AC powered'").strip() + ")")
    browse("busy")
    time.sleep(20)
    picture("0-busy-page")
    time.sleep(20)
    print(sh("top -b -n 1 -m 6 | tail -7"))
    open_monitor()
    time.sleep(5)
    rows = [t for t, _, _ in screen()]
    print("  " + " | ".join(rows))
    picture("3-cpu")
    swipe_up()
    rows = [t for t, _, _ in screen()]
    print("  " + " | ".join(rows))
    picture("4-cpu-list")
    percent = next((float(rows[i + 1 + j].rstrip("%")) for i, t in enumerate(rows) if BURNER_NAME in t and i + 2 < len(rows)
                    for j in range(2) if re.match(r"^[\d.]+%$", rows[i + 1 + j])), 0)
    ok("the busy web page is blamed on its browser", percent >= 4, f"{percent}% of the phone over the time watched")

    print("== RAM and services")
    tap("RAM + swap")
    time.sleep(3)
    picture("5-ram")
    print("  " + " | ".join(t for t, _, _ in screen()))
    sh(f"am force-stop {BURNER}")
    browse("hum")
    time.sleep(12)
    print("  Android says: " + sh("dumpsys activity services | grep -B30 'isForeground=true' | grep -E 'ServiceRecord|isForeground'").replace("\n", " "))
    open_monitor()
    swipe_up()
    for _ in range(3):
        tap("Services")
        time.sleep(4)
        # A tap on a page that still moves only stops it.
        if any(t.endswith("services") and t != "Google Play services" for t, _, _ in screen()):
            break
    picture("6-services")
    rows = [t for t, _, _ in screen()]
    print("  " + " | ".join(rows))
    ok("services are listed", any("services" in t.lower() and t != "Services" for t in rows))
    # Android 13 doesn't tell what kind of service it is.
    kind = "media playback" if int(sh("getprop ro.build.version.sdk")) >= 34 else "PlaybackListenerService"
    ok("the music is an active service", "Active services" in rows and any(kind in t for t in rows))

    print("== one app, and Stop app")
    browse("busy")
    time.sleep(12)
    open_monitor()
    swipe_up()
    tap("CPU, 5 min")
    ok("its page opens", open_row(BURNER_NAME, "Processes (CPU"))
    picture("7-app")
    count = f"ps -A -o NAME | grep -c {BURNER}"
    before = sh(count)
    tap("Stop app")
    picture("8-stop")
    tap("Stop")
    said = shows("not running any more", 12)
    after = sh(count)
    ok("it's really gone", int(before) > 1 and after == "0", f"{before} processes before, {after} after")
    ok("the screen says so", bool(said))
    picture("9-stopped")
    print("  a stop from anyone else: " + sh(f"content call --uri content://{PKG}.monitor --method attach").replace("\n", " ")[:200])

    print("== touching the graph")
    open_monitor()
    time.sleep(2)
    hold = subprocess.Popen(["adb", "shell", "input swipe 700 1150 720 1150 6000"])
    time.sleep(4)
    picture("10-touch")
    hold.wait()

    print("== the launcher's process ends")
    pid = helper_pid()
    seen = log().count("the launcher has me")
    was = sh(f"pidof {PKG}")
    end_launcher()
    home()
    ok("it has a new process", sh(f"pidof {PKG}") not in ("", was), was + " → " + sh(f"pidof {PKG}"))
    ok("the same helper finds it again", bool(wait_for("it", lambda: log().count("the launcher has me") > seen, 15)) and helper_pid() == pid)
    open_monitor()
    ok("with its memory of the last minutes", bool(shows("CPU, last 5 minutes")) and not shows("Just started", 3))
    print(log())

    print("== the launcher is updated (same APK again, new place)")
    print(adb("install", "-r", args.apk, timeout=180))
    home()
    new = wait_for("a new helper", lambda: helper_pid() if helper_pid() not in ("", pid) else None, 40)
    ok("the helper restarted itself from the new APK", bool(new), str(new))

if want("cost"):
    print("== what it costs")
    time.sleep(8)


    def ticks():
        f = sh(f"cat /proc/{helper_pid()}/stat").rsplit(")", 1)[-1].split()
        return int(f[11]) + int(f[12])


    a = ticks()
    time.sleep(30)
    print(f"  nobody looking: {(ticks() - a) / 30:.2f}% of one core, {sh('ls /proc | grep -c ^[0-9]')} processes")
    open_monitor()
    a = ticks()
    time.sleep(30)
    print(f"  screen open: {(ticks() - a) / 30:.2f}% of one core")
    print("  memory: " + sh(f"dumpsys meminfo {helper_pid()} | sed -n '/App Summary/,/TOTAL SWAP/p'").strip())

if want("live"):
    print("== the live notification")

    ok("it's off unless you want it", not live_on())
    browse("still")
    time.sleep(25)
    before = cost()
    open_monitor()
    tap("Live notification")
    tap("Live notification: off")
    time.sleep(1)
    print("  Android asks: " + " | ".join(t for t, _, _ in screen()))
    tap("Allow")
    ok("it's on after allowing notifications", bool(shows("Live notification: on")) and live_on())
    picture("16-live-settings")
    browse("still")
    time.sleep(25)
    after = cost()
    for n in before:
        print(f"  {n}: {before[n]:.2f}% → {after[n]:.2f}% of one core")
    # Not system_server: it does so much else that its numbers go up and down on their own.
    extra = sum(after[n] - before[n] for n in before if n != "system_server")
    ok("it's cheap", extra < 3, f"{extra:.2f}% of one core more, all together")

    browse("busy")
    time.sleep(25)
    picture("17-status-bar", top=150)
    texts = [t for t, _, _ in shade()]
    print("  " + " | ".join(texts))
    picture("17-live-small")
    # Android unfolds it by itself if it's the first one: then the app has a row of its own.
    ok("it blames the app that's on the screen", any(re.match(r"CPU \d+% · " + BURNER_NAME + r" \d+%", t) for t in texts)
       or next((t for t in texts[texts.index("CPU, last 5 minutes"):][1:] if not re.match(r"[\d.]+%", t)), "") == BURNER_NAME)
    unfold()
    texts = [t for t, _, _ in screen()]
    print("  " + " | ".join(texts))
    picture("18-live-big")
    ok("unfolded it has everything", all(any(t.startswith(w) for t in texts) for w in ("CPU ", "RAM", "Swap", BURNER_NAME, "0%")))
    sh("cmd uimode night yes")
    time.sleep(8)
    unfold()
    picture("19-live-dark")
    sh("cmd uimode night no")
    time.sleep(6)
    sh("cmd statusbar collapse")
    top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -1")
    ok("and all the while the app stayed in front", BURNER in top, top.strip())
    time.sleep(2)  # while it's still closing, it won't open again
    shade()
    tap("CPU ", exact=False)
    ok("tapping it opens What's running", bool(shows("CPU, last 5 minutes")))

    sh("input keyevent SLEEP")
    time.sleep(3)
    a = cpu_of(PKG)[PKG]
    time.sleep(20)
    ok("with the screen off it rests", cpu_of(PKG)[PKG] - a <= 3, f"{cpu_of(PKG)[PKG] - a} ticks in 20 s")
    sh("input keyevent WAKEUP; wm dismiss-keyguard")
    time.sleep(2)
    home()

    shade()
    unfold()
    tap("Switch off")
    ok("its button switches it off", bool(wait_for("it to go", lambda: not live_on(), 10)))
    sh("cmd statusbar collapse")
    open_monitor()
    tap("Live notification")
    ok("and the switch knows", tap("Live notification: off"))
    ok("on again with one tap", bool(shows("Live notification: on")) and live_on())
    end_launcher()
    home()
    ok("it's back after the launcher's process ended", bool(wait_for("it", live_on, 15)))
    print(adb("install", "-r", args.apk, timeout=180))
    home()
    ok("and after an update", bool(wait_for("it", live_on, 15)))
    wait_for("a new helper", helper_pid, 40)
    print(sh("logcat -d -s FingertipLive")[-1500:])

if want("battery"):
    print("== the battery")
    DATA = f"/data/data/{PKG}/databases"

    def recorded(what="time, charge, level, plugged, screen"):
        """What's in the launcher's battery record, read behind its back."""
        copy = f"{args.out}/battery-check.db"
        sh(f"su 0 sh -c 'cp {DATA}/battery.db* /data/local/tmp/ && chmod 666 /data/local/tmp/battery.db*'")
        for end in ("", "-wal", "-shm"):
            if os.path.exists(copy + end):
                os.remove(copy + end)
            adb("pull", f"/data/local/tmp/battery.db{end}", copy + end)
        sh("rm -f /data/local/tmp/battery.db*")
        with sqlite3.connect(copy) as db:
            return db.execute(f"SELECT {what} FROM samples ORDER BY rowid").fetchall()

    def flush():
        """The record is written in batches, and whenever the screen goes off or on."""
        sh("input keyevent SLEEP")
        time.sleep(3)
        sh("input keyevent WAKEUP; wm dismiss-keyguard")
        time.sleep(3)

    def open_battery():
        home()
        sh("input swipe 540 1750 540 1750 900")
        time.sleep(1)
        return tap("Battery")

    def read_all(name, pages=6):
        """Scrolls through the page, a picture each; returns all texts."""
        out = []
        for i in range(pages):
            now = [t for t, _, _ in screen()]
            if out and now == out[-1]:
                break
            out.append(now)
            picture(f"{name}{i + 1}")
            sh("input swipe 540 1900 540 600 900")
            time.sleep(1.5)
        return [t for page in out for t in page]

    sh("dumpsys battery unplug; dumpsys battery set status 3; dumpsys battery set level 80")
    ok("the menu opens it", open_battery())
    ok("nothing is recorded before you say so", bool(shows("Keep a battery record")) and any(t == "80%" for t, _, _ in screen()))
    picture("30-battery-new")
    tap("Start recording")
    ok("it says what comes next", bool(shows("and its health shows up here")))
    ok("and that it's too early for the time left", bool(shows("How long it lasts: too early to tell")))
    picture("31-battery-empty")
    home()
    for level in (79, 78):
        sh(f"dumpsys battery set level {level}")
        time.sleep(2)
    sh("dumpsys battery set ac 1")
    time.sleep(2)
    for level in range(79, 84):
        sh(f"dumpsys battery set level {level}")
        time.sleep(1.5)
    sh("dumpsys battery unplug; dumpsys battery set status 3")
    time.sleep(1)
    flush()
    rows = recorded()
    print("  " + " ".join(f"{level}{'+' if plugged else ''}{'' if lit else '*'}" for _, _, level, plugged, lit in rows))
    levels = [r[2] for r in rows]
    ok("every step is written down", all(n in levels for n in (80, 79, 78, 81, 82, 83)))
    ok("the cable too", any(r[3] for r in rows) and not rows[-1][3])
    ok("and the screen going off and on", any(not r[4] for r in rows) and rows[-1][4])

    print("== what recording costs")
    browse("still")
    flush()
    time.sleep(10)
    n, a = len(recorded()), cpu_of(PKG)[PKG]
    time.sleep(180)
    used = (cpu_of(PKG)[PKG] - a) / 180
    flush()
    more = len(recorded()) - n - 2
    ok("a line a minute", 2 <= more <= 4, f"{more} in 3 minutes")
    ok("it costs next to nothing", used < 0.5, f"{used:.2f}% of one core")
    end_launcher()
    home()
    sh("dumpsys battery set level 70")
    flush()
    ok("it goes on after the launcher's process ended", any(level == 70 for _, _, level, _, _ in recorded()))
    open_battery()
    swipe_up()
    swipe_up()
    tap("Stop recording")
    time.sleep(1)

    print("== with a year on record")
    use_record()
    sh("dumpsys battery set level 54")
    wait_for("the helper", helper_pid, 20) or print(sh(COMMAND, timeout=90))
    time.sleep(3)
    open_battery()
    tap("When new", exact=False)
    sh("input keyevent MOVE_END; for i in 1 2 3 4 5 6; do input keyevent DEL; done; input text 5000")
    time.sleep(1)
    picture("32-battery-design")
    tap("Save")
    time.sleep(2)
    texts = read_all("33-battery")
    print("  " + " | ".join(dict.fromkeys(texts)))
    ok("health", any("of 5,000 mAh" in t for t in texts))
    ok("the last charge", "Last charge" in texts and any("→ 86%" in t and "mAh" in t for t in texts))
    ok("screen on and off", "Screen on" in texts and "Screen off" in texts)
    ok("time left", any(t.startswith("About ") and "left with the screen on" in t for t in texts))
    ok("the last 30 days", any(t.startswith("On average") for t in texts))
    ok("without usage access it says how to get it", any(t.startswith("Open usage access") for t in texts))
    open_battery()
    for _ in range(3):
        if any(t == "Open usage access" for t, _, _ in screen()):
            break
        swipe_up()
    tap("Open usage access")
    time.sleep(2)
    ok("the button opens that page", "settings" in front().lower(), front())
    picture("34-usage-access")
    home()
    ok("back home the battery is still there", bool(shows("Allow it through the helper")))
    tap("Allow it through the helper")
    time.sleep(3)
    ok("the helper gives it", "allow" in sh(f"cmd appops get {PKG} GET_USAGE_STATS"), sh(f"cmd appops get {PKG} GET_USAGE_STATS"))
    ok("and the apps have names", bool(shows("What the battery lost while")))
    picture("35-battery-apps")
    print("  " + " | ".join(t for t, _, _ in screen()))
    for language, title in (("pl", "Bateria"), ("de", "Akku")):
        sh(f"cmd locale set-app-locales {PKG} --user 0 --locales {language}")
        time.sleep(2)
        home()
        sh("input swipe 540 1750 540 1750 900")
        time.sleep(1)
        tap(title)
        time.sleep(3)
        read_all(f"36-battery-{language}-", 3)
    sh(f"cmd locale set-app-locales {PKG} --user 0 --locales en")
    time.sleep(3)

    print("== the record as a file")
    open_battery()
    for _ in range(9):
        if any(t == "Save as CSV" for t, _, _ in screen()):
            break
        swipe_up()
    picture("37-save")
    tap("Save as CSV")
    time.sleep(2)
    ok("Android asks where to", tap("Save", seconds=20))
    ok("it's saved", bool(wait_for("the file", lambda: sh("ls /sdcard/Download/fingertip-battery*.csv 2>/dev/null | head -1").endswith(".csv"), 15)))
    table = sh("cat /sdcard/Download/fingertip-battery*.csv", timeout=120).splitlines()
    print("  " + " / ".join(table[:2] + table[-1:]) + f" ({len(table)} lines)")
    ok("with everything in it", len(table) > 5000 and all(line.count(",") == 13 for line in table))
    sh("rm -f /sdcard/Download/fingertip-battery*.csv")
    # More words, more lines of buttons.
    sh(f"cmd locale set-app-locales {PKG} --user 0 --locales pl")
    time.sleep(2)
    home()
    sh("input swipe 540 1750 540 1750 900")
    time.sleep(1)
    tap("Bateria")
    time.sleep(3)
    for _ in range(9):
        swipe_up()
    ok("three buttons fit in Polish too", all(w in texts_of(screen()) for w in ("Zapisz jako CSV", "Usuń")))
    picture("38-record-pl")
    sh(f"cmd locale set-app-locales {PKG} --user 0 --locales en")
    time.sleep(3)
    home()

    print("== the battery as a notification")

    def close_shade():
        sh("cmd statusbar collapse")
        time.sleep(1)

    if posted(1):
        open_monitor()
        tap("Live notification")
        tap("Live notification: on")
        home()
    ok("it's off unless you want it", not posted(2))
    browse("still")
    time.sleep(25)
    before = cost()
    # Emulators have a charge counter that never moves: the made-up record ends exactly there.
    counter = rows[-1][1]
    use_record(str(counter))
    open_battery()
    time.sleep(2)
    tap("Battery notification")
    ok("the bell opens its settings", tap("Battery notification: off"))
    time.sleep(1)
    tap("Allow")
    ok("it asks for the record first", bool(shows("come from the battery record")))
    picture("40-note-ask")
    tap("Start recording")
    ok("then it's on", bool(shows("Battery notification: on")) and bool(wait_for("it", lambda: posted(2), 10)))
    ok("without the live one", not posted(1))
    picture("41-note-settings")
    browse("still")
    time.sleep(6)
    title, text, long, group = notice(2)
    print("  " + " | ".join((title, text, long.replace("\n", " / "), group)))
    ok("now and how long it lasts", title.startswith("Now: −") and title.endswith("left)"))
    ok("the average", text.startswith("Average: −") and "mAh)" in text and "%/h" in text)
    ok("unfolded: screen on and off too", "Screen on: −" in long and re.search(r"Screen off: (−|too early)", long) is not None)
    sh("cmd statusbar expand-notifications")
    time.sleep(2)
    picture("42-note")
    sh("input swipe 540 1150 540 1500 400")
    time.sleep(1)
    picture("43-note-unfolded")
    sh("cmd uimode night yes")
    time.sleep(3)
    picture("44-note-dark")
    sh("cmd uimode night no")
    time.sleep(2)
    close_shade()

    browse("still")
    time.sleep(25)
    after = cost()
    for n in before:
        print(f"  {n}: {before[n]:.2f}% → {after[n]:.2f}% of one core")
    extra = sum(after[n] - before[n] for n in before if n != "system_server")
    ok("it's cheap", extra < 1.5, f"{extra:.2f}% of one core more, all together")
    sh("input keyevent SLEEP")
    time.sleep(3)
    a = cpu_of(PKG)[PKG]
    time.sleep(20)
    ok("with the screen off it rests", cpu_of(PKG)[PKG] - a < 3, f"{cpu_of(PKG)[PKG] - a} ticks in 20 s")
    sh("input keyevent WAKEUP; wm dismiss-keyguard")
    time.sleep(2)

    flush()
    means = [m for m, lit in recorded("mean, screen")[-12:]]
    ok("the average current with the screen on is written down", any(m > 0 for m in means), str(means))

    print("== an update while another app is open")
    browse("still")
    time.sleep(3)
    was, looked = sh(f"pidof {PKG}"), len(recorded())
    print(adb("install", "-r", args.apk, timeout=180))
    ok("the notification is back by itself", bool(wait_for("it", lambda: sh(f"pidof {PKG}") not in ("", was) and posted(2), 30)))
    ok("without going to the home screen", BURNER in front(), front())
    flush()
    ok("and the battery record goes on", len(recorded()) > looked, f"{looked} → {len(recorded())}")

    print("== next to the live one, and in it")
    home()
    open_battery()
    tap("Battery notification")
    sh("input keyevent BACK")
    open_monitor()
    tap("Live notification")
    tap("Live notification: off")
    ok("both are up", bool(wait_for("both", lambda: posted(1) and posted(2), 15)))
    browse("still")
    time.sleep(15)
    sh("cmd statusbar expand-notifications")
    time.sleep(2)
    picture("46-both")
    print("  groups: " + notice(1)[3] + " " + notice(2)[3])
    ok("not bundled up", "Aggregate" not in notice(2)[3] and notice(1)[3] != notice(2)[3])
    close_shade()

    def settings():
        open_monitor()
        tap("Live notification")
        tap("Battery notification: on")

    settings()
    ok("they can be one", tap("Part of the live notification: off") and bool(wait_for("one", lambda: posted(1) and not posted(2), 15)))
    picture("47-together-settings")
    for i, folded in enumerate(("CPU and battery", "CPU and memory", "battery")):
        if i:
            settings()
            tap(("CPU and battery", "CPU and memory")[i - 1], exact=False)
            time.sleep(1)
        browse("still")
        time.sleep(7)
        shade()
        # Android unfolds the topmost one by itself now and then, and unfolded it always begins with the CPU.
        if "Switch off" in texts_of(screen()):
            unfold("CPU ", "Collapse")
        texts = texts_of(screen())
        print(f"  {folded}: " + " | ".join(texts)[:400])
        wants = {"CPU and battery": ("CPU ", "Now: −"), "CPU and memory": ("CPU ", "RAM "), "battery": ("Now: −", "Average: −")}[folded]
        ok(f"folded, it shows: {folded}", all(any(t.startswith(w) for t in texts) for w in wants))
        picture(f"48-together-{i + 1}")
        if i == 0:
            unfold()
            texts = texts_of(screen())
            print("  unfolded: " + " | ".join(texts)[:700])
            ok("unfolded there's everything, and the button", any(re.search(r"Screen off: (−|too early)", t) for t in texts) and "Switch off" in texts)
            picture("49-together-unfolded")
            sh("settings put system font_scale 1.3")
            time.sleep(8)
            picture("50-together-large-text")
            ok("in large type too", bool(wait_for("it", lambda: "Switch off" in texts_of(screen()), 30)))
            sh("settings put system font_scale 1.0")
            time.sleep(3)
        close_shade()
    shade()
    unfold("Now:")
    tap("Switch off")
    ok("the button switches off both", bool(wait_for("them to go", lambda: not posted(1) and not posted(2), 10)))
    close_shade()
    open_battery()
    tap("Battery notification")
    tap("Battery notification: off")
    ok("on again with one tap", bool(wait_for("it", lambda: posted(2), 10)))
    end_launcher()
    ok("it's back after the launcher's process ended", bool(wait_for("it", lambda: posted(2), 25)))
    sh("dumpsys battery set ac 1; dumpsys battery set status 2")
    ok("on the cable it says +", bool(wait_for("+", lambda: notice(2)[0].startswith("Now: +"), 20)), notice(2)[0])
    ok("no average yet, and it says so", notice(2)[1] == "Average: too early to tell" and "counts in small steps" in notice(2)[2], notice(2)[2])
    ok("it knows the cable", "Wired charger" in notice(2)[2], notice(2)[2])
    sh("dumpsys battery set ac 0; dumpsys battery set wireless 1")
    ok("from the cable to the pad", bool(wait_for("it", lambda: "Wireless charger" in notice(2)[2], 20)), notice(2)[2])
    browse("still")
    time.sleep(6)
    sh("cmd statusbar expand-notifications")
    time.sleep(2)
    unfold("Now:")
    picture("51-too-early")
    close_shade()
    sh("dumpsys battery unplug; dumpsys battery set status 3")
    sh(f"su 0 am start -n {PKG}/.MainActivity -a {PKG}.BATTERY")
    ok("tapping it opens the battery screen", bool(shows("Last charge")))
    home()
    sh(f"su 0 am startservice -n {PKG}/.monitor.LiveService -a battery_off")
    ok("its button switches it off", bool(wait_for("it to go", lambda: not posted(2), 10)))
    print(sh("logcat -d -s FingertipLive | tail -8")[-1500:])

    print("== cable or wireless")
    sh("dumpsys battery set wireless 1; dumpsys battery set status 2")
    time.sleep(3)
    use_record("--wireless")
    open_battery()
    time.sleep(2)
    ok("on top it says what it's charging with", any(t.endswith("Wireless charger") for t in texts_of(screen())))
    picture("52-wireless")
    every = texts_of(screen())
    for _ in range(9):
        if any(t.startswith("Every phone charges slower") for t in texts_of(screen())):
            break
        swipe_up()
        every += texts_of(screen())
    texts = texts_of(screen())
    print("  " + " | ".join(texts))
    speeds = [int(t[:-3]) for t in texts if re.fullmatch(r"\d+%/h", t)]
    seen = [t for t in every]
    ok("health goes by the current, not by what the phone believes", any(re.match(r"Holds 4,[3-6]\d\d mAh of 5,000", t) for t in seen) and any("full: 4,900 mAh" in t for t in seen),
       str([t for t in seen if "mAh" in t][:4]))
    ok("both next to each other", "Cable" in texts and "Wireless" in texts and len(speeds) >= 2, str(speeds))
    ok("the cable is faster in this one", len(speeds) >= 2 and speeds[0] > speeds[1] * 1.5, str(speeds))
    picture("53-cable-or-wireless")
    for _ in range(5):
        if any(t == "Battery settings" for t, _, _ in screen()):
            break
        swipe_up()
    ok("it says what the phone does with a full battery", any("the battery rests" in t for t in texts_of(screen())))
    picture("54-full")
    tap("Battery settings")
    time.sleep(3)
    ok("the button opens the battery settings", "settings" in front().lower(), front())
    home()
    for language, title in (("pl", "Bateria"), ("de", "Akku")):
        sh(f"cmd locale set-app-locales {PKG} --user 0 --locales {language}")
        time.sleep(2)
        home()
        sh("input swipe 540 1750 540 1750 900")
        time.sleep(1)
        tap(title)
        time.sleep(3)
        for _ in range(9):
            if any(t in ("Kabel", ) for t in texts_of(screen())):
                break
            swipe_up()
        picture(f"53-cable-or-wireless-{language}")
    sh(f"cmd locale set-app-locales {PKG} --user 0 --locales en")
    time.sleep(3)
    home()
    sh("dumpsys battery reset")
    print(sh("logcat -d -s FingertipBattery FingertipHelper | grep -v beginning | tail -8")[-1500:])

if want("sleep"):
    print("== who keeps the phone awake")

    def battery_page():
        for _ in range(3):
            home()
            sh("input swipe 540 1750 540 1750 900")
            time.sleep(1.5)
            # Right after a new start the menu may be redrawn under the finger.
            if tap("Battery", seconds=5) and "Launcher settings" not in texts_of(screen()):
                break
        time.sleep(2)

    def find_on_page(text):
        for _ in range(7):
            if any(text in t for t, _, _ in screen()):
                return True
            sh("input swipe 540 1700 540 900 600")
            time.sleep(1.5)
        return False

    sh("dumpsys battery unplug; dumpsys battery set status 3; dumpsys battery set level 60; dumpsys batterystats --reset")
    sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS; cmd appops set {PKG} GET_USAGE_STATS allow")
    battery_page()
    if any(t == "Start recording" for t, _, _ in screen()):
        tap("Start recording")
        time.sleep(2)
    use_record(re.search(r"Charge counter: (\d+)", sh("dumpsys battery")).group(1), "--fresh")
    battery_page()
    ok("no rate for a minute with the screen off, and it says so", find_on_page("too early to tell") and find_on_page("counts in small steps"))
    print("  " + " | ".join(texts_of(screen())))
    picture("69-too-early")
    # A night in which something kept the phone from sleeping, in place of the record.
    use_record("--awake")
    home()
    wait_for("the helper", helper_pid, 20) or print(sh(COMMAND, timeout=90))
    time.sleep(5)
    # And somebody who does it for real: a hum in Chrome with the screen off.
    browse("hum")
    time.sleep(8)
    sh("input keyevent SLEEP")
    time.sleep(110)
    print("  " + sh("dumpsys power | grep _WAKE_LOCK").strip().replace("\n", "\n  "))
    sh("input keyevent WAKEUP; wm dismiss-keyguard")
    ok("after a bad night there's a word about it", bool(wait_for("it", lambda: posted(4), 30)))
    print("  " + " | ".join(notice(4)[:3]))
    ok("it says how bad", "slept only 0% of the time" in notice(4)[1], notice(4)[1])
    # Its player moves in the notifications, and a screen that never rests can't be read.
    sh(f"am force-stop {BURNER}")
    time.sleep(2)
    shade()
    unfold("Your phone hardly sleeps")
    picture("70-sleep-note")
    ok("a tap opens the battery", tap("What to do") and bool(shows("Health")))
    ok("and the word is gone", bool(wait_for("that", lambda: not posted(4), 5)))
    ok("it has a part about sleep", find_on_page("What kept it awake"))
    sh("input swipe 540 1500 540 1100 600")
    time.sleep(2)
    texts = texts_of(screen())
    print("  " + " | ".join(texts))
    picture("71-sleep")
    ok("it names who did it, and why", BURNER_NAME in texts and any(t.startswith("Sound") for t in texts))
    # It can also be in the list above, of what used the battery.
    items = screen()
    heading = next((y for t, _, y in items if t.startswith("What kept it awake")), 0)
    row = next(((x, y) for t, x, y in items if t == BURNER_NAME and y > heading), None)
    if row:
        sh(f"input tap {row[0]} {row[1]}")
        time.sleep(1.5)
    ok("with something to do about it", bool(shows("played or recorded sound")) and any(t.lower() == "app info" for t, _, _ in screen()))
    picture("72-sleep-why")
    sh("input keyevent BACK")
    time.sleep(1)
    find_on_page("Tell me when it hardly sleeps")
    tap("Tell me when it hardly sleeps: on")
    ok("the word can be switched off", bool(shows("Tell me when it hardly sleeps: off")))
    begin = time.time()
    size = len(sh("dumpsys batterystats --charged"))
    print(f"  Android's report: {size // 1024} KB in {time.time() - begin:.1f} s")
    for language, title in (("pl", "Bateria"), ("de", "Akku")):
        sh(f"cmd locale set-app-locales {PKG} --user 0 --locales {language}")
        time.sleep(2)
        home()
        sh("input swipe 540 1750 540 1750 900")
        time.sleep(1)
        tap(title)
        time.sleep(6)
        find_on_page({"pl": "Co nie dawało", "de": "Was es wach"}[language])
        sh("input swipe 540 1500 540 1100 600")
        time.sleep(2)
        picture(f"73-sleep-{language}")
    sh(f"cmd locale set-app-locales {PKG} --user 0 --locales en")
    sh("dumpsys battery reset")
    time.sleep(3)
    home()
    print(sh("logcat -d -s FingertipBattery FingertipHelper | grep -v beginning | tail -8")[-1500:])

if want("manage"):
    print("== managing apps")
    # Somebody uses the calendar, so that's nothing to suggest.
    sh("monkey -p com.google.android.calendar -c android.intent.category.LAUNCHER 1", timeout=30)
    time.sleep(8)
    home()
    sh("input swipe 540 1750 540 1750 900")
    time.sleep(1)
    tap("Launcher settings")
    picture("60-settings")
    sh("logcat -c")
    begin = time.time()
    ok("the launcher's settings open it", tap("Manage apps"))
    ok("it's there with what came with the phone", bool(shows("Came with the phone, safe to disable", 60)))
    print(f"  after {time.time() - begin:.0f} s")
    time.sleep(3)
    texts = texts_of(screen())
    print("  " + " | ".join(texts)[:900])
    picture("61-ballast")
    counts = {t: int(re.sub(r"\D", "", x.split("\n")[1])) for t in ("Likely bloatware", "All", "Disabled") for x in texts if x.startswith(t + "\n")}
    everything = len(sh("pm list packages -u --user 0").split())
    ok("the counts make sense", counts.get("All", 0) >= everything - 3 and 0 < counts.get("Likely bloatware", 0) < 100, f"{counts}, {everything} packages")

    # Android itself switches one off after the start now and then (NFC, where there's none).
    before = set(sh("pm list packages -d").split())

    ok("what's in use isn't suggested", len(texts) > 10 and "Calendar" not in texts)

    def off():
        return set(sh("pm list packages -d").split()) - before

    if ok("all of them are selected at once", tap("Select all")):
        n = counts["Likely bloatware"]
        ok("and counted", bool(shows(f"Selected: {n}")))
        picture("62-selected")
        tap("Disable")
        ok("it asks first", bool(shows("Disable these apps?")) and not off())
        picture("63-ask")
        tap("Disable")
        ok("done, and it says so", bool(shows(f"Disabled: {n}", 90)))
        time.sleep(2)
        picture("64-done")
        ok("Android agrees", len(off()) == n, f"{len(off())} of {n}")
        print("  " + " ".join(sorted(off())))
        ok("undone in one go", tap("Undo"))
        ok("Android agrees again", bool(wait_for("them", lambda: not off(), 60)), " ".join(sorted(off())))
    tap(f"Disabled\n{counts.get('Disabled', 0)}")
    time.sleep(2)
    print("  " + " | ".join(texts_of(screen()))[:900])
    picture("65-off")
    tap(f"All\n{counts.get('All', 0)}")
    time.sleep(2)
    picture("66-all")

    print("== removed for this user, by some other tool")
    egg = "com.android.egg"
    name = next(t for t in ("Android Easter Egg", "Android S Easter Egg") if t in texts)
    sh(f"pm uninstall --user 0 {egg}")
    ok("it's gone", egg not in sh(f"pm list packages --user 0 {egg}"))
    home()
    sh("input swipe 540 1750 540 1750 900")
    time.sleep(1)
    tap("Launcher settings")
    tap("Manage apps")
    shows("Came with the phone, safe to disable", 60)
    tap(f"Disabled\n{counts.get('Disabled', 0) + 1}")
    ok("listed as removed", bool(shows("Removed")))
    tap(name)
    tap("Enable")
    ok("and back again", bool(wait_for("it", lambda: egg in sh(f"pm list packages --user 0 {egg}"), 30)))
    tap(f"All\n{counts.get('All', 0)}")
    tap("Search apps")
    sh("input text systemui")
    time.sleep(3)
    sh("input keyevent KEYCODE_BACK")
    time.sleep(1)
    print("  " + " | ".join(texts_of(screen()))[:500])
    tap("System UI", seconds=8)
    ok("the phone's own parts are locked, and it says why", bool(shows("may not even start")))
    picture("67-locked")
    sh("input keyevent KEYCODE_BACK")
    for language in ("pl", "de"):
        sh(f"cmd locale set-app-locales {PKG} --user 0 --locales {language}")
        time.sleep(2)
        home()
        sh("input swipe 540 1750 540 1750 900")
        time.sleep(1)
        tap({"pl": "Ustawienia launchera", "de": "Launcher-Einstellungen"}[language])
        tap({"pl": "Zarządzaj aplikacjami", "de": "Apps verwalten"}[language])
        time.sleep(12)
        picture(f"68-{language}")
    sh(f"cmd locale set-app-locales {PKG} --user 0 --locales en")
    time.sleep(3)
    home()
    print(sh("logcat -d -s FingertipHelper AndroidRuntime | grep -v beginning | tail -12")[-1800:])

if want("shizuku"):
    print("== stopping the helper from the screen")
    open_monitor()
    if tap("Helper"):
        tap("Stop the helper")
    ok("it ended", bool(wait_for("the helper to end", lambda: not helper_pid(), 10)))
    ok("the screen explains again", bool(shows("need the helper")))

    if args.shizuku:
        print("== Shizuku, from not even installed to running, with nothing but the guide")
        open_monitor()
        tap("Start it with Shizuku")
        time.sleep(1)
        picture("11-guide-install")
        ok("it says where to get Shizuku", bool(shows("Install Shizuku")) and any(t == "GitHub" for t, _, _ in screen()))
        tap("GitHub")
        time.sleep(6)
        top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -1")
        ok("the button opens Shizuku's releases in the browser", BURNER in top, top.strip())
        print(adb("install", "-r", args.shizuku, timeout=180))
        lib = sh(f"dirname $(pm path {SHIZUKU} | cut -d: -f2)") + "/lib/" + sh("ls $(dirname $(pm path " + SHIZUKU + " | cut -d: -f2))/lib") + "/libshizuku.so"

        def start_shizuku():
            sh(f"am start -n {SHIZUKU}/moe.shizuku.manager.MainActivity")
            time.sleep(4)
            print(sh(lib, timeout=60)[-300:])
            time.sleep(3)

        home()
        ok("back home the guide is still there, one step further", bool(shows("✓  Install Shizuku")))
        # This emulator is like a phone fresh out of the box: developer options hidden.
        sh("settings put global development_settings_enabled 0")
        ok("developer options are hidden: it says how to get them", bool(shows("Developer options are still hidden")))
        picture("12-guide-developer")
        tap("About phone")
        time.sleep(3)
        top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -1")
        ok("and the button opens that page", "settings" in top.lower(), top.strip())
        sh("settings put global development_settings_enabled 1")
        home()
        ok("back home it goes on with Shizuku", bool(shows("Start via Wireless debugging")))
        picture("12-guide-start")
        tap("Open Shizuku")
        time.sleep(4)
        top = sh("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -1")
        ok("its button opens Shizuku", SHIZUKU in top, top.strip())
        start_shizuku()
        home()
        ok("Shizuku runs: on to the last step", bool(shows("✓  Start Shizuku")))
        picture("12-guide-allow")
        tap("Allow and start")
        time.sleep(3)
        picture("12-shizuku-asks")
        print("  " + " | ".join(t for t, _, _ in screen()))
        tap("Allow all the time", seconds=10)
        ok("Shizuku started the helper", bool(wait_for("the helper", helper_pid, 25)), helper_pid())
        ok("and the screen has it", bool(shows("CPU, last 5 minutes")))
        picture("13-through-shizuku")

        print("== in Polish and in German")
        for language in ("pl", "de"):
            sh(f"cmd locale set-app-locales {PKG} --user 0 --locales {language}")
            time.sleep(2)
            home()
            sh("input swipe 540 1750 540 1750 900")
            time.sleep(1)
            tap({"pl": "Co teraz działa", "de": "Was gerade läuft"}[language])
            time.sleep(5)
            picture(f"14-{language}")
            swipe_up()
            picture(f"15-{language}")
        sh(f"cmd locale set-app-locales {PKG} --user 0 --locales en")
        time.sleep(5)  # Android writes that down with a delay

        print("== after a restart of the phone")
        had_live = live_on()
        # Or Shizuku tries to start itself over Wi-Fi, and Android's question about that covers the screen.
        sh(f"am force-stop {SHIZUKU}; pm disable-user --user 0 {SHIZUKU}; pkill shizuku_server; settings put global adb_wifi_enabled 0")
        time.sleep(8)  # Android writes that down with a delay
        adb("reboot")
        time.sleep(10)
        adb("wait-for-device", timeout=300)
        wait_for("Android", lambda: sh("getprop sys.boot_completed") == "1", 240)
        time.sleep(15)
        sh("input keyevent 82")
        for _ in range(5):
            if not any("wireless debugging" in t for t, _, _ in screen()):
                break
            print("  Android asks about wireless debugging: no, thanks")
            sh("settings put global adb_wifi_enabled 0")
            tap("Cancel")
            time.sleep(4)
        home()
        ok("the helper is gone, as expected", not helper_pid())
        # If the live notification's part didn't get it already. Android 13 forgets it over a restart if it comes from here.
        sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        if had_live:
            ok("the live notification is back", bool(wait_for("it", live_on, 20)))
            texts = [t for t, _, _ in shade()]
            ok("and says what it needs", any("need the helper" in t for t in texts), " | ".join(texts)[:300])
            picture("20-live-no-helper")
            sh("cmd statusbar collapse")
        open_monitor()
        ok("the screen explains again", bool(shows("need the helper")))
        home()
        ok("a few minutes later there's a reminder", bool(wait_for("it", lambda: posted(3), 200)))
        print("  " + " | ".join(notice(3)[:3]))
        shade()
        picture("21-reminder")
        sh("cmd statusbar collapse")
        sh(f"pm enable {SHIZUKU}")
        start_shizuku()
        home()
        ok("with Shizuku back, the helper comes back by itself", bool(wait_for("the helper", helper_pid, 40)), helper_pid())
        ok("and the reminder is gone", not posted(3))

    print("== adb itself restarts (what switching USB debugging off and on does)")
    print("  " + adb("root"))
    time.sleep(5)
    adb("wait-for-device", timeout=60)
    print("  the helper: " + (helper_pid() or "gone"))
    if not helper_pid():
        adb("unroot")
        time.sleep(5)
        adb("wait-for-device", timeout=60)
        print(sh(COMMAND, timeout=90))

if want("tablet"):
    print("== a tablet gets the setup of a phone")
    sh("settings put system accelerometer_rotation 0; settings put system user_rotation 0")
    sh("wm size 1200x1920; wm density 240")
    time.sleep(8)
    home()
    here = [line.strip() for line in sh("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER").splitlines()
            if "/" in line and PKG not in line]
    here = list(dict.fromkeys(here))[:12]
    missing = {"org.mozilla.firefox/.App": "Firefox", "com.fsck.k9/.activity.MessageList": "K-9 Mail"}
    setup = {
        "format": "fingertip-launcher", "version": 1, "screen": 411, "favourites": here[:5] + list(missing) + here[5:],
        "names": {here[0]: "My own name"}, "labels": missing, "look": {"homeSize": 40},
    }
    with open(f"{args.out}/setup.json", "w") as f:
        json.dump(setup, f)
    adb("push", f"{args.out}/setup.json", "/sdcard/Download/fingertip-launcher-setup.json")
    sh("content call --uri content://media --method scan_volume --arg external_primary")
    # The way it goes after a transfer: the file is in the downloads, and you tap it there.
    sh("am start -a android.intent.action.VIEW_DOWNLOADS")
    time.sleep(4)
    picture("80-downloads")
    ok("a tap on the file gets to the launcher", tap("fingertip-launcher-setup.json", exact=False) and bool(shows("What should come over?")))
    picture("81-what")
    ok("it knows that the sizes are a phone's", bool(shows("Sizes (chosen on a different")))
    tap("Import")
    ok("it says which apps aren't here", bool(shows("Firefox")) and bool(shows("K-9 Mail", 3)))
    picture("82-missing")
    sh("input keyevent BACK")
    time.sleep(1)
    sh("input keyevent BACK")
    home()

    def names():
        """Where the names on the home screen are: {name: (x, y)}."""
        return {t: (x, y) for t, x, y in screen() if t in labels_here}

    def columns(places):
        """How many different x there are, give or take a pixel."""
        xs = sorted(x for x, _ in places.values())
        return 1 + sum(b - a > 5 for a, b in zip(xs, xs[1:]))

    labels_here = set()
    seen = [t for t, _, _ in screen()]
    print("  " + " | ".join(seen))
    labels_here = {t for t in seen if not re.match(r"[\d:]+$|\w{3}, ", t)}
    ok("the names are there, yours included", "My own name" in labels_here and len(labels_here) >= min(10, len(here)), str(len(labels_here)))
    upright = names()
    picture("83-tablet-upright")
    ok("upright they're below each other", columns(upright) == 1)

    sh("settings put system user_rotation 1")
    time.sleep(4)
    ok("the home screen turns with the tablet", "1920" in sh("dumpsys window displays | grep -m1 -o 'cur=[0-9x]*'"), sh("dumpsys window displays | grep -m1 'cur='").strip()[:160])
    beside = names()
    picture("84-tablet-beside")
    ok("on its side they're all there", len(beside) == len(upright), f"{len(beside)} of {len(upright)}")
    ok("and beside the clock", bool(beside) and all(x > 960 for x, _ in beside.values()), str(beside))

    # What the app list calls them: some more than there are on the home screen.
    apps = labels_here | {"Camera", "Files", "Gmail", "Google", "Play Store", "YouTube", "Safety", "Wallpapers", "TalkBack", "Voice Search", "WebView Browser Tester"}
    apps -= {"My own name"}

    def menu(*path):
        """Long-press an empty spot, then these rows."""
        home()
        sh("input swipe 200 950 200 950 900")
        time.sleep(1)
        return all(tap(row, exact=False) for row in path)

    menu("Launcher settings", "Appearance")
    picture("85-tablet-appearance")
    ok("the other way is one tap away", tap("In landscape: clock beside", exact=False) and bool(shows("In landscape: apps in two columns")))
    home()
    two = names()
    picture("86-tablet-columns")
    ok("two columns", columns(two) == 2 and len(two) == len(upright), str(two))
    menu("Launcher settings", "Appearance", "In landscape: apps in two")
    ok("or as when it's upright", bool(shows("In landscape: same as upright")))
    home()
    picture("87-tablet-same")
    ok("without losing any", len(names()) == len(upright))
    menu("Launcher settings", "Appearance", "In landscape: same as")
    menu("Launcher settings")
    sh("input swipe 960 800 960 250 400")
    time.sleep(1)
    picture("88-tablet-settings")
    ok("the missing ones can be found again", bool(shows("Not installed here: 2")))
    tap("Send setup to another", exact=False)
    time.sleep(4)
    ok("sending opens Android's share sheet", PKG not in front(), front())
    print("  " + " | ".join(t for t, _, _ in screen())[:500])
    picture("89-tablet-share")
    sh("input keyevent BACK")

    print("== the other pages on a wide screen")
    menu("Battery")
    time.sleep(3)
    picture("90-tablet-battery")
    menu("What's running")
    time.sleep(6)
    picture("91-tablet-monitor")
    sh("input tap 200 1050")
    time.sleep(1.5)
    ok("a tap beside it does nothing", bool(shows("CPU, last 5 minutes", 3)))
    for side, x in (("left", 200), ("right", 1750)):
        sh(f"input swipe {x} 1000 {x} 200 400")  # a thumb at the edge
        time.sleep(1.5)
        ok(f"a thumb at the {side} edge scrolls it", not shows("CPU, last 5 minutes", 3))
        sh(f"input swipe {x} 200 {x} 1100 200")
        time.sleep(2)
        sh(f"input swipe {x} 200 {x} 1100 200")
        time.sleep(2)
        ok("and back", bool(shows("CPU, last 5 minutes", 5)))
    home()
    sh("input swipe 960 900 960 300 200")
    time.sleep(3)
    picture("92-tablet-list")
    rows = {}
    for t, x, y in screen():
        if t in apps:
            rows.setdefault(y, []).append((x, t))
    print("  " + " / ".join(" | ".join(t for _, t in sorted(r)) for _, r in sorted(rows.items())))
    ok("the app list has three columns", max((len(r) for r in rows.values()), default=0) == 3)
    in_order = [t for _, r in sorted(rows.items()) for _, t in sorted(r)]
    ok("read like a book", in_order == sorted(in_order, key=str.lower), str(in_order))
    sh("input motionevent DOWN 1899 330")  # above the keyboard
    time.sleep(1.5)
    picture("94-tablet-letter")
    sh("input motionevent UP 1899 330")
    time.sleep(2)
    picture("95-tablet-after-letter")
    ok("the letters take over from the keyboard", "mInputShown=true" not in sh("dumpsys input_method | grep -o 'mInputShown=[a-z]*' | head -1"))
    sh("input text sett")
    time.sleep(2)
    ok("searching works as before", tap("Settings") and "com.android.settings" in front(), front())
    home()
    sh("settings put system user_rotation 0")
    time.sleep(3)
    sh("input swipe 600 1400 600 700 200")
    time.sleep(3)
    picture("96-tablet-list-upright")
    by_y = {}
    for t, x, y in screen():
        if t in apps:
            by_y.setdefault(y, []).append(t)
    ok("two columns when it's upright", max((len(r) for r in by_y.values()), default=0) == 2)
    home()
    sh("settings put system user_rotation 1")
    time.sleep(3)

    print("== and a phone again")
    sh("wm size reset; wm density reset; settings put system user_rotation 0")
    time.sleep(8)
    home()
    phone = names()
    picture("93-phone")
    ok("the same names on a phone", len(phone) == len(upright), f"{len(phone)} of {len(upright)}")

print("== the launcher is uninstalled")
adb("uninstall", PKG)
ok("the helper ends by itself", bool(wait_for("the helper to end", lambda: not helper_pid(), 40)))

print("== the helper's log")
print(log())
print("== crashes")
print(sh("logcat -d -b crash | tail -60"))
print("\nFAILED: " + ", ".join(failed) if failed else "\nall good")
sys.exit(1 if failed else 0)
