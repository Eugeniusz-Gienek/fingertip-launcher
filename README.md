[![Build](https://github.com/Eugeniusz-Gienek/fingertip-launcher/actions/workflows/build.yml/badge.svg)](https://github.com/Eugeniusz-Gienek/fingertip-launcher/actions/workflows/build.yml)

# Fingertip Launcher

<img src="fastlane/metadata/android/en-US/images/icon.png" width="96" align="right" alt="icon">

A text-first Android home screen (launcher). Big clock on top, the apps a user actually uses underneath, swiping up
for the rest and just start typing. That's pretty much it.

[<img src=".github/badges/apk.png" alt="Download the APK" height="48" align="middle">](https://github.com/Eugeniusz-Gienek/fingertip-launcher/releases/latest)
[<img src=".github/badges/obtainium.png" alt="Get it on Obtainium" height="48" align="middle">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22io.github.eugeniusz_gienek.fingertip%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FEugeniusz-Gienek%2Ffingertip-launcher%22%2C%22author%22%3A%22Eugeniusz-Gienek%22%2C%22name%22%3A%22Fingertip%20Launcher%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22fingertip-launcher%5C%22%2C%5C%22includePrereleases%5C%22%3Afalse%7D%22%7D)
[<img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="72" align="middle">](https://eugeniusz-gienek.github.io/fingertip-launcher/fdroid/repo?fingerprint=6384C1795DAD8E51619A4583DD677FFD650CECEC9FACC83977D9B636E6C41F9E)

The first button opens the newest release, tap `fingertip-launcher-….apk` there. It's for Android 13 or newer.
`fingertip-actions-….apk` is the [plugin](#fingertip-actions-the-plugin) for locking the screen and the power menu, only if you
want those. With Obtainium or F-Droid you also get the updates. [More about that](#download)

I built it because the launcher I used before was, first of all, closed source and it kept doing small annoying
things (opening an app when the search had one match left, forgetting my app names after
updates) - and there was no other similar launcher which would be configurable enough to make these simple things
just work. So this one does exactly what you tell it and nothing on its own.

No ads, no account, no tracking. It doesn't even have the internet permission.

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="160" alt="Home screen">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="160" alt="All apps with the A–Z strip">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" width="160" alt="Wallpaper library">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="160" alt="Gestures">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.png" width="160" alt="Launcher actions">
</p>

## What's in it

- Clock and date. Tap the clock for alarms, the date for your calendar, next alarm underneath
- Your own list of apps on the home screen, your order, your names. Updates don't reset them
- Swipe up: all apps A to Z, keyboard already open, type to filter. Search skips dashes and
  spaces so "tmo" finds T-Mobile. It never launches anything by itself
- A–Z strip beside the list to jump around (can be turned off)
- Icons are optional: original colours or monochrome (uses the app's themed icon when it has
  one), left or right of the name, your own picture per app
- Optional bottom bar of icons
- Gestures: swipe up / down / left / right, double-tap, tap on clock or date. Each one opens an
  app, runs a launcher action or does nothing
- Launcher actions that sit on the home screen or the bottom bar like apps: all apps,
  notifications, quick settings, lock screen, power menu, alarms, calendar, launcher settings
- App shortcuts on top of an app's long-press menu, hidden apps
- Wallpaper library. Every wallpaper you set through the launcher is kept as a copy so you never
  have to hunt for that one picture again. There's a small crop and scale editor shaped like
  your screen (zoom out for bars in any colour, overlay the home screen to see how it'll look)
- "Rescue current wallpapers" copies the wallpapers that are set right now into the library
- Colours (automatic from the wallpaper, or your own), sizes for everything, clock and date
  formats, alignment
- An About page with a CPU-Z style "This device" page, because why not
- "What's running": sort of htop for the phone, see below
- Battery: its health, what drains it, how it charges, day by day. See below
- "Manage apps": find the ballast that came with the phone and disable it, several apps at once. See below
- Export and import of your whole setup, icon pictures included. Or send it straight to your other
  device, see below
- Tablets too: the home screen turns with the tablet and in landscape the clock moves beside the apps. If you'd
  rather have the apps in two columns or everything as in portrait, that's in Appearance. The app list has columns
  too and the A–Z strip still finds its letter: its apps light up and the others step back. When there are more apps
  than fit below each other (on a phone as well) they get a second column instead of falling off the screen
- Long-press empty space for everything else. Every menu has Back at the top and the back
  gesture goes one step up

## The same setup on another device

Launcher settings → "Send setup to another device" opens Android's share sheet. Quick Share is the easy one if both
devices are yours but Bluetooth, a messenger or a cloud folder work too. The launcher only hands over the file, it
still never goes online itself.

On the other device tap the file (it's in the downloads, or in the notification saying it arrived), or use "Import
setup". You choose what comes over: the apps, names and icons, gestures, colours, sizes, the rest. Coming from a phone to a
tablet the sizes are left out unless you tick them. Apps you don't have there yet are listed and one tap looks for them in
your app store. They keep their place so they show up where they belong as soon as they're installed.

It's a copy and not a sync: what you change later on one device stays there until you send it again.

## Fingertip Actions (the plugin)

Locking the screen (double-tap on empty space) and opening the power menu need a small separate
app in `actions/`. Android only allows those through an accessibility service and Play Protect
gets nervous about sideloaded apps that have one, so I kept it out of the launcher. Its service
listens to no events and can't read the screen, and it only takes orders from Fingertip Launcher
(checked by package name, so it works even when the two are signed differently). Without the
plugin the launcher works fine and tells you what to install if you ask for a lock.

## What's running

For the moments when the phone turns into a small heater and you want to know who did it. Long-press
empty space → What's running (it's also a launcher action, so a gesture or the bottom bar can open it).

- CPU, RAM and swap meters, battery temperature and how much power it draws
- CPU graph of the last 5 minutes with the busiest apps in colour. Touch it to see who was busy at
  that moment
- Apps sorted by CPU (5 minutes or right now) or by RAM and swap
- Foreground and background services with how long they've been running
- Tap an app for its processes, and to stop it
- The same as a live notification on top of any app, if you want it (see below)

Without any setup you get the totals: RAM, swap, battery temperature. Android doesn't let a normal app
see what the other apps use, but it lets adb, so everything per app needs a helper: a small part of
the launcher that runs with adb's rights. Two ways to start it:

**From a computer**, with USB debugging on:

```sh
adb shell 'CLASSPATH=$(pm path io.github.eugeniusz_gienek.fingertip | cut -d: -f2) app_process / io.github.eugeniusz_gienek.fingertip.monitor.Helper'
```

Then you can unplug the phone. Leave USB debugging on, switching it off ends the helper. Some phones also
end it when the USB mode changes: Developer options → Default USB configuration → "No data transfer"
helps, and on a Sony don't tap the USB dialog that pops up after plugging in.

**With [Shizuku](https://github.com/RikkaApps/Shizuku)**, no computer needed: tap "Start it with Shizuku" and
the launcher takes you through it, from where to install Shizuku to the last tap. After that the helper
starts by itself whenever Shizuku runs.

Either way it's gone after a restart of the phone. The computer way means running the command again;
Shizuku has to be started again too, but newer versions can do that on their own (Android 13+, on a
Wi-Fi network you trust). Updating the launcher is fine, the helper restarts itself from the new
version, and when you uninstall the launcher it ends too. It keeps the 5 minutes in memory only,
writes nothing down, never goes online and talks to nobody but the launcher. Tap "Helper" at the top of
the screen to stop it.

So you don't have to think of it: if the helper was in use and still isn't back a few minutes after a
restart, there's one quiet notification that gets you to the right place. "Stop reminding me" is right on
it, and the launcher settings bring it back.

### Live notification

Opening "What's running" sends the app you suspect to the background, and there it often behaves. So
all of this also comes as a notification you can pull down over the app: the CPU graph, the 3 busiest
apps, RAM and swap, battery temperature and power. The CPU load sits in the status bar as a number,
visible without pulling anything down (or RAM, or battery temperature, or just an icon).

Off by default. The bell at the top of "What's running" switches it on, and there you choose what's in
it and how often it refreshes (every 5 seconds unless you change it). Tap the notification to get to
"What's running", or its "Switch off" button if you've seen enough. With the screen off it does nothing
at all, and it's not shown on the lock screen.

### Good to know

Percentages are of the whole phone, so 100% means all cores busy. RAM is what belongs to the app
alone, without shared libraries and graphics memory.

## Battery

Long-press empty space → Battery (or tap the battery line in "What's running"; it's a launcher action
too). On top there's the present: level, power, current, temperature and how long it lasts with the
screen on and off, judging by your last week. Everything below needs a record, so tap "Start
recording" first. From then on the launcher writes the battery level down when it changes, plus once a
minute while the screen is on. It never wakes the phone for that.

- **Health**: what the battery holds now against what it held when new. It's measured from your own
  charges: how many mAh went in for how many percent. A charge of 25% or more in one go counts, longer
  ones count more, and the number is the average of the last ten. If the capacity when new is wrong
  (it comes from what the phone's maker told Android), tap it and type in the right one.
  Many phones have a "charge counter" that doesn't count: it's the percentage times what the phone believes a
  full battery is, and that can be years old. So the current is measured instead, wherever the phone tells it,
  and what the phone itself believes stands below for comparison
- **What Android says**: charge cycles (Android 14+) and, with the helper running, Android's own health
  figure. Not every phone fills those in
- **Cable or wireless**: which is faster and which makes the battery warmer. Shows up after your first wireless
  charge. Every phone charges slower as it fills up, so only the percents you've charged both ways are compared
- **Full and on the charger**: how long it sat there at 100% in the last week, and what your phone does then:
  run off the charger and let the battery rest (some call that bypass charging) or keep working it. Being full
  and warm ages a battery either way, so there's a button to the battery settings, where many phones have a
  charging limit
- **Last charge**: wired, wireless or a USB port, power over time, mAh, how warm it got, and the wear
- **Since the last charge**: % per hour with the screen on and off, and how much of the time the phone
  really slept
- **What used it**: what the battery lost while each app was on the screen. That needs usage access,
  which Android grants on a page of its own; the launcher takes you there, or gets it through the
  helper with one tap
- **Day by day**: the last 30 days

The wear is a rule of thumb: lithium batteries last about twice as long for every 0.1 V you stay below
full, down to roughly 70%. So the last few percents cost the most, and stopping at 80% is a lot
cheaper than going to 100%. Good for comparing charges, not for predicting the day your battery dies.

What an app "used" is everything the phone needed meanwhile, so a sync in the background lands on the
app in front. Good enough to see that it's the game and not the reader.

Until the first measured charge the percentages go by the phone's own charge counter, which usually is
closer to the truth than what the battery held when new.

Details are kept for 40 days and the charges for good, all of it inside the launcher. At the bottom of the
screen you can stop recording, save the record as a CSV file for a spreadsheet or your own scripts, or delete it.

### Deep sleep

With the screen off a phone should be fast asleep most of the time. If yours isn't, some app doesn't let it,
and you pay for that in battery without ever seeing it. The battery screen says how much of the time it really
slept since the last charge.

With the helper running it also says who kept it awake, for how long, and what the reason probably is: a
background job without an end, sound, location, sync, or the Bluetooth or Wi-Fi chip being kept busy. Tap one
for what you can do about it. The Home Assistant app gets a word of its own because its "Persistent
connection" keeps the phone awake around the clock, and that's not easy to find out.

After a really bad stretch (4 hours or more with the screen off and less than a fifth of it asleep) there's one
quiet notification. Once a day at most, once a week if it's the same app again, and never because of music.
"Stop telling me" is right on it, and the battery screen switches it on again. It needs the battery record.

The names come from Android's own statistics (`dumpsys batterystats` and `dumpsys power`), the reasons from
what the app calls its wake lock. So the "who" is solid and the "why" an educated guess.

### Battery notification

The short version, always at hand: the current right now and how long it will last, and below that the
average since the cable came out (mA, % per hour, mAh altogether). Unfold it for screen on and screen
off on their own. On the charger it's the same the other way round, with the time until full. The time
in the header counts from when the cable went in or came out.

With the screen on, the average comes from the current, read every 5 seconds. The total comes from the battery's
own charge counter, and what's left of it is what went away with the screen off. (Going by the counter alone
doesn't work: it's often late, so a short look at the phone ends up under "screen off", and its mAh can be too
big, see Health.) That counter moves in small steps, so shortly after unplugging there's little to go by. Then
it says "too early to tell" instead of a number that isn't one yet.

Off by default. The bell at the top of the battery screen switches it on, or the menu of the live
notification. There you also choose what's in the status bar (level, temperature or just an icon) and
whether it's a notification of its own or part of the live one. In that case you pick what the folded one
shows: CPU, battery, or a line of each. It works without the helper but needs the battery record.

If your Android puts the two into one bundle and that bothers you, make them one.

The time left goes by how it went since the last charge, and during the first hours also by your last
week, so ten minutes of a game don't make it panic. Like the other one it rests while the screen is
off. This one does show on the lock screen, there's nothing secret about it.

## Manage apps

Launcher settings → Manage apps. For everything the maker, the carrier and Google thought you'd want.

- **Likely bloatware**: came with the phone, safe to disable according to a list that lots of people
  have contributed to, and not opened in the last 30 days. What's on your home screen, or does a job as
  browser, assistant and so on, isn't suggested
- **All**: everything that's installed, because something always slips through. A dot and a few words say how
  safe an app is to disable, and the ⓘ has the rest of what's known about it
- **Disabled**: what's off already, also from other tools or from adb, and how to get it back

Select as many as you like and disable or enable them in one go; there's an Undo right after. It does what
`adb shell pm disable-user --user 0 <package>` does: the app doesn't run and disappears, but nothing is
deleted. Apps removed with `pm uninstall --user 0` are listed too, "Enable" brings them back.

Android lets adb do that but no app, so this needs the helper from [What's running](#whats-running). If it
isn't running, the page takes you through starting it.

Some apps are locked, and tapping one says why: those without which the phone may not start, the ones you're
using right now (keyboard, phone, messages, accessibility), and the last other home screen, because one day you
might need a way back.

What's known about the apps comes from [Universal Android Debloater Next
Generation](https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation). The
list is a part of the launcher (`tools/make-app-list.py` makes it), nothing is looked up online. It's in English
in every language, and it's people's experience, not a guarantee.

## Permissions - just these

- No internet
- `REQUEST_DELETE_PACKAGES`: so "Uninstall" in the long-press menu can ask Android to do it
- `SET_WALLPAPER`, `EXPAND_STATUS_BAR`: what they say
- `MANAGE_EXTERNAL_STORAGE` and `READ_MEDIA_IMAGES`: only for "Rescue current wallpapers".
  Android 14+ shows an app the current wallpaper only with both (the docs mention only the
  first one, the phone checks both). Both are off until you allow them, photo access is handed
  back right after the copy and the launcher reminds you to switch All files access off again
- `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SPECIAL_USE`: for the live and the battery
  notification, and for the two rare ones (the helper isn't running, the phone hardly sleeps). Android asks
  you when you switch one on
- `PACKAGE_USAGE_STATS`: only for "What used it" on the battery screen, to know which app was on the
  screen when. Off until you allow it in Android's settings
- `moe.shizuku.manager.permission.API_V23`: to talk to Shizuku, if you use it for "What's running". It
  does nothing until you allow the launcher in Shizuku

## Translations

The launcher follows your phone's language, or you can pick one just for it (Android 13+).
Most translations are machine made, so if something sounds off in your language a PR is very
welcome.

## Download

The buttons are [at the top](#fingertip-launcher). APKs are attached to the [releases](https://github.com/Eugeniusz-Gienek/fingertip-launcher/releases):
the launcher, and Fingertip Actions if you want lock / power menu. Android 13 or newer.
[Obtainium](https://github.com/ImranR98/Obtainium) can follow the releases for you so you don't
have to check that page.

The Obtainium button at the top adds the launcher. For the plugin there's
[a second one](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22io.github.eugeniusz_gienek.fingertip.actions%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FEugeniusz-Gienek%2Ffingertip-launcher%22%2C%22author%22%3A%22Eugeniusz-Gienek%22%2C%22name%22%3A%22Fingertip%20Actions%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22fingertip-actions%5C%22%2C%5C%22includePrereleases%5C%22%3Afalse%7D%22%7D).

There's also an F-Droid repository with the same APKs (both apps), for F-Droid and the other apps
that read F-Droid repos. [Open it on your phone](https://eugeniusz-gienek.github.io/fingertip-launcher/fdroid/repo?fingerprint=6384C1795DAD8E51619A4583DD677FFD650CECEC9FACC83977D9B636E6C41F9E), or add it in the app under
Settings → Repositories:

```
https://eugeniusz-gienek.github.io/fingertip-launcher/fdroid/repo?fingerprint=6384C1795DAD8E51619A4583DD677FFD650CECEC9FACC83977D9B636E6C41F9E
```

The **Development build** pre-release is whatever is on `main` right now, just for trying things
out. Same signing key as the releases, so you can switch between them without losing your setup.

## Checking the APK

All release APKs (launcher and plugin) are signed with the same key. To check one with
[AppVerifier](https://github.com/soupslurpr/AppVerifier), copy this:

```
io.github.eugeniusz_gienek.fingertip
3B:7F:48:51:F7:FA:B1:B6:1A:BB:55:A8:3C:EC:6B:93:F2:24:DE:6C:70:5F:71:2B:E1:E3:ED:F5:D2:08:BF:24
```

(for the plugin it's `io.github.eugeniusz_gienek.fingertip.actions` with the same digest)

Or on a computer: `apksigner verify --print-certs fingertip-*.apk` should show the SHA-256 digest
`3b7f4851f7fab1b61abb55a83cec6b93f224de6c705f712be1e3edf5d208bf24`.

## Building

JDK 17+ and the Android SDK (`ANDROID_HOME` set):

```sh
./gradlew testDebugUnitTest   # tests, in a simulated Android
./gradlew assembleRelease     # unsigned release APKs
```

"What's running" depends on how a real Android behaves, so `tools/device-test.py` tries it on one: it
installs the APK over adb, taps through the screen and checks what it says. CI does that in
emulators with Android 13, 15 and 16.

Release signing comes from environment variables (`SIGNING_KEYSTORE`, `SIGNING_STORE_PASSWORD`,
`SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`). Without them you just get unsigned APKs. CI reads
them from repository secrets; the key itself never goes in the repo.

To release: bump `versionCode` / `versionName` in `app/build.gradle.kts` (and in
`actions/build.gradle.kts` if the plugin changed), add
`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`, then tag `v<versionName>` and push
the tag (or publish a release with that tag on the Releases page; CI attaches the APKs).

## Bugs and ideas

Please open an [issue](https://github.com/Eugeniusz-Gienek/fingertip-launcher/issues).

## Privacy

Nothing is collected or sent anywhere, the launcher has no internet access at all. Details in
[PRIVACY.md](PRIVACY.md).

## Licence

GPL-3.0-or-later, see [LICENSE](LICENSE).

Bundled: Poppins font (SIL Open Font License, `app/src/main/assets/licences/OFL.txt`), Material
Symbols for the menu icons (Apache License 2.0, `app/src/main/assets/licences/Apache-2.0.txt`) and the
Shizuku API library (MIT, `app/src/main/assets/licences/MIT-Shizuku-API.txt`). What "Manage apps" knows about
apps comes from Universal Android Debloater Next Generation (GPL-3.0).
