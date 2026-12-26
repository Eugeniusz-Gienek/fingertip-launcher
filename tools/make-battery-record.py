#!/usr/bin/env python3
"""A made-up battery record for trying out (and photographing) the battery screen without waiting a year:

    make-battery-record.py battery.db [counter] [--awake | --fresh]

[counter]: µAh that the charge counter shows at the end. It then starts from anywhere, as on some phones.
[--awake]: the last stretch is a night of 7 hours in which something kept the phone from sleeping.
[--fresh]: unplugged only three minutes ago, and the screen went off after two of them.
A phone with 5,000 mAh when new, 14 months old, charged most nights, unplugged 3 hours ago.
"""
import os
import random
import sqlite3
import sys
import time

MIN, HOUR, DAY = 60_000, 3_600_000, 86_400_000
random.seed(7)
no_sleep, fresh = "--awake" in sys.argv, "--fresh" in sys.argv
sys.argv = [a for a in sys.argv if a not in ("--awake", "--fresh")]
path = sys.argv[1]
if os.path.exists(path):
    os.remove(path)
db = sqlite3.connect(path)
db.executescript("""
CREATE TABLE android_metadata (locale TEXT);
INSERT INTO android_metadata VALUES ('en_US');
CREATE TABLE samples (time INTEGER NOT NULL, elapsed INTEGER NOT NULL, awake INTEGER NOT NULL, boot INTEGER NOT NULL,
  charge INTEGER NOT NULL, level INTEGER NOT NULL, tenths INTEGER NOT NULL, millivolts INTEGER NOT NULL,
  microamps INTEGER NOT NULL, plugged INTEGER NOT NULL, screen INTEGER NOT NULL);
CREATE INDEX samples_time ON samples (time);
CREATE TABLE charges (start INTEGER PRIMARY KEY, stop INTEGER NOT NULL, ms INTEGER NOT NULL, from_level INTEGER NOT NULL,
  to_level INTEGER NOT NULL, gained INTEGER NOT NULL, capacity INTEGER NOT NULL, max_tenths INTEGER NOT NULL, peak_watts REAL NOT NULL);
PRAGMA user_version = 1;
""")

now = int(time.time() * 1000)
full = 4_512_000

# The older charges: only what's kept for good.
for day in range(420, 40, -4):
    start = now - day * DAY - random.randint(0, 3 * HOUR)
    low, top = random.randint(15, 45), random.choice([80, 85, 90, 100])
    capacity = int(5_000_000 * (0.985 - 0.08 * (420 - day) / 420) * random.gauss(1, 0.008))
    ms = int((top - low) * 1.4 * MIN)
    db.execute("INSERT INTO charges VALUES (?,?,?,?,?,?,?,?,?)",
               (start, start + ms, ms, low, top, capacity * (top - low) // 100, capacity, random.randint(330, 390), random.uniform(17, 24)))

# The last weeks, minute by minute where it matters.
rows = []
t = now - 33 * DAY
elapsed, awake = 5 * HOUR, 2 * HOUR
charge = full * 0.88


def pass_time(ms, step, used_per_hour, screen, asleep=0.0, tenths=300, watts=0.0, plugged=False):
    global t, elapsed, awake, charge
    end = t + ms
    while t < end:
        level = int(charge * 100 / full + 1e-9)
        w = watts * random.uniform(0.93, 1.07)
        if plugged and level > 60:
            w *= max(0.12, 1 - (level - 60) / 45)
        rows.append((t, elapsed, awake, 1, int(charge) // 1000 * 1000, level, int(tenths + random.uniform(-6, 6)), 3600 + level * 7,
                     int((1 if plugged else -1) * w / (3.6 + level * 0.007) * 1_000_000), int(plugged), int(screen)))
        d = min(step, end - t)
        if plugged:
            charge = min(full * 0.995, charge + w / 3.9 * 1_000_000 * d / HOUR * 0.92)
        else:
            charge = max(full * 0.05, charge - used_per_hour * random.uniform(0.8, 1.2) * d / HOUR)
        t += d
        elapsed += d
        awake += int(d * (1 - asleep))


last = now - (8 if no_sleep else 3) * HOUR - 6 * MIN
while t < last - DAY:
    day_end = t + DAY
    for _ in range(5):
        pass_time(random.randint(20, 65) * MIN, MIN, random.uniform(420_000, 720_000), True, tenths=325, watts=2.2)
        pass_time(random.randint(100, 200) * MIN, 20 * MIN, 31_000, False, asleep=0.9, tenths=280, watts=0.1)
    top = random.choice([0.8, 0.85, 0.9, 0.9, 0.99])
    while charge < full * top and t < day_end:
        pass_time(MIN, MIN, 0, False, tenths=365, watts=21, plugged=True)
    if t < day_end:
        pass_time(day_end - t, 20 * MIN, 31_000, False, asleep=0.9, tenths=270, watts=0.1)
t = last - 70 * MIN
elapsed += HOUR
awake += HOUR
charge = full * 0.24
while charge < full * 0.86:
    pass_time(MIN, MIN, 0, False, tenths=int(300 + 80 * charge / full), watts=22, plugged=True)
stretches = ((True, 38), (False, 420), (True, 500)) if no_sleep else ((True, 2), (False, 1)) if fresh else \
    ((True, 38), (False, 55), (True, 24), (False, 20), (True, 500))
for screen, minutes in stretches:
    pass_time(min(minutes * MIN, now - t), MIN if screen else 10 * MIN, 610_000 if screen else 62_000 if no_sleep else 30_000, screen,
              asleep=0.0 if screen or no_sleep else 0.88, tenths=335 if screen else 290, watts=2.4 if screen else 0.1)
if fresh:  # that ended a while ago
    rows = [(r[0] + now - t,) + r[1:] for r in rows]
if len(sys.argv) > 2:
    shift = int(sys.argv[2]) - rows[-1][4]
    rows = [r[:4] + (r[4] + shift,) + r[5:] for r in rows]
db.executemany("INSERT INTO samples VALUES (?,?,?,?,?,?,?,?,?,?,?)", rows)
db.commit()
db.close()
print(f"{len(rows)} samples, {os.path.getsize(path) // 1024} KB")
