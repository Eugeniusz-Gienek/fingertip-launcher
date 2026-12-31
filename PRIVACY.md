# Privacy

Fingertip Launcher and Fingertip Actions don't collect anything and don't send anything anywhere.
Neither app has the internet permission, so they couldn't even if they wanted to.

What stays on your phone, inside the launcher's own storage:

- your setup (home list, names, gestures, look)
- your custom icon pictures
- the wallpaper library: copies of the wallpapers you set through the launcher, added yourself, or
  rescued
- the battery record, if you started it: level, charge, temperature, voltage and current with the time,
  and whether the screen was on. Details go after 40 days, one line per charge stays until you delete
  the record (at the bottom of the battery screen)

Export writes your setup to a file you choose, "Save as CSV" does the same with the battery record, and
"Save to Pictures" puts wallpapers into your Pictures folder. "Send setup to another device" hands your setup
(which apps are on your home screen is in there too) to the app you pick in the share sheet and from there on it's
that app's business. Nothing else leaves the launcher. Uninstalling it removes everything above.

"What's running" can use a helper, but only if you start it yourself (from a computer with adb, or
through Shizuku). It runs with adb's rights, sees which apps and services are running and how much
CPU and memory they use, and can stop an app when you ask for it. For "Manage apps" it lists what's
installed and when each app was last opened, and disables or enables the apps you choose. It keeps the last 5 minutes in
memory, saves nothing, and only answers the launcher. adb's rights would include going online; the
helper has no code for that. It ends when you stop it, when the phone restarts and when the launcher is
uninstalled.

The live notification shows the same numbers. It's off until you switch it on, it isn't shown on the
lock screen and it isn't passed on to watches and the like.

The battery notification shows the battery's current, averages and time left, which are no secret, so it
does show on the lock screen. It's off until you switch it on, and isn't passed on either.

"What used it" on the battery screen asks Android which app was on the screen when (usage access, off
until you allow it). The launcher reads that when you open the screen and doesn't write it down. The
helper can give the launcher this access when you tap the button for it, and it can read Android's own
figure for the battery's health and its statistics about which apps kept the phone awake. The launcher
shows those and doesn't write them down, except for the name of the last app it told you about.

Fingertip Actions has an accessibility service because that's the only way Android lets an app lock
the screen or open the power menu. It listens to no events and can't see what's on the screen, and
it only does something when Fingertip Launcher asks it to.

The permissions and why each one is there are listed in the [README](README.md#permissions---just-these).
