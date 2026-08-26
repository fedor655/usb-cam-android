# Why this app exists

USB Cam is small and plain on purpose. It is a reaction to what else is available
for plugging a USB endoscope into an Android phone — a category dominated by one
kind of app, of which **"USB Endoscope app Android 10+"** (`net.usb.usby4`, by
Easy Connect Apps, ~4.8 million installs, rated 3.57/5) is a representative
example.

This is a summary of what a static analysis of that app found. It names no
exploitable details; the point is to explain the design choices here, not to
provide a how-to against anyone.

## What that app is made of

Decompiled, the app is **34,480 classes**. By origin:

- **~42%** advertising and analytics — two ad networks plus three analytics SDKs
- **~35%** other libraries
- **~21%** androidx / kotlin
- **~1.3%** the app's own code

The camera engine itself is open-source ([saki4510t/UVCCamera]); the app is a
thin layer over it, wrapped in advertising. The reviews reflect the experience:
the recurring complaints are full-screen ads, constant upgrade prompts, and
instability.

## Security and privacy problems (in outline)

Found by reading the decompiled code, reported here only in general terms:

1. **A hardcoded API credential** shared across every install, embedded in the
   APK. Anyone who extracts it controls the associated service for all users of
   one feature. *(Being disclosed to the developer privately; no specifics here.)*

2. **Cloud passwords stored in plaintext.** Credentials for third-party storage
   services are kept unencrypted in app preferences, and `allowBackup="true"`
   lets them into device backups.

3. **Settings keyed off translatable strings.** Preference keys are derived from
   translated UI text, so changing the device language — or an update editing a
   translation — makes the app read settings from different keys and silently
   reset them.

4. **Cleartext traffic enabled globally** at a current target SDK, and a required
   Wi-Fi feature flag that makes no sense for a USB device (a leftover from the
   IP-camera app this was derived from).

USB Cam has none of this by construction: no network permission at all, no
analytics, no stored credentials, one permission (`CAMERA`).

## The one thing that app gets right

Its live preview is clean — it does not show the torn frames most endoscope apps
do. Not through cleverness: it uses the saki4510t library **unmodified**, and
that library discards frames damaged in transit over USB before delivering them.
The app inherited the fix; it didn't write it.

The widely-used fork this project builds on, [shiyinghan/UVCAndroid], had
**removed** that check. USB Cam restores it in [a patched build][fork], which is
what makes its preview clean for the right reason rather than by accident. The
full story is in the main [README](README.md).

## Responsible disclosure

The credential issue is being reported to the developer before any public detail
is published, following standard coordinated-disclosure practice: notify, allow
time to fix, then disclose without the exploitable specifics.

**Who to contact:** Easy Connect Apps, via the *Developer contact → Email*
address on the app's Google Play listing
(`play.google.com/store/apps/details?id=net.usb.usby4`). The first message should
not contain the credential itself — offer it, confirm the recipient, then send it
over a channel they choose, and keep a dated copy of what was sent.

**If the developer does not respond, or you want the platform involved:** Google
Play accepts reports about apps that break its Developer Program Policies —
including insecure handling of user data — through its report form:
`support.google.com/googleplay/workflow/11036849` (also reachable from the app's
Play page → three-dot menu → *Flag as inappropriate*). This is the right channel
for a policy or security concern; it is separate from user reviews, which are for
sharing experience and are not read as bug reports. Coordinated disclosure still
comes first: give the developer a chance to fix it before escalating.

[saki4510t/UVCCamera]: https://github.com/saki4510t/UVCCamera
[shiyinghan/UVCAndroid]: https://github.com/shiyinghan/UVCAndroid
[fork]: https://github.com/fedor655/UVCAndroid/tree/restore-damaged-frame-check
