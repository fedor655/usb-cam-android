# USB Cam Min

A minimal Android viewer for USB (UVC) cameras and endoscopes. Live preview, stills,
video. No ads, no analytics, no network access at all.

It exists because the popular apps in this niche are mostly advertising with a camera
attached, and because they share a defect worth fixing properly: on a cheap endoscope
at 640×480 they show frames that were damaged in transit over USB.

## What it does

- Live preview from any UVC camera over USB OTG
- Stills to `Pictures/UsbCamMin`, video to `Movies/UsbCamMin` — both visible in the gallery
- Picks the sharpest mode the device offers, up to 720p
- Drops frames damaged in transit instead of drawing them

That is the whole feature list. There are two buttons.

## Why frames tear, and what this does about it

A UVC camera streams over isochronous USB transfers, which have no retransmission. When
a packet is lost, the payload headers carry no byte offset, so the driver simply appends
whatever arrives next — everything below the point of loss ends up shifted sideways,
leaving a vertical seam through the picture.

At 640×480 the camera this was developed against streams uncompressed YUYV: 614 400
bytes per frame, 18.4 MB/s, about 2304 bytes per USB microframe against the 3072 the
endpoint advertises. Close enough to the limit that packets go missing regularly —
measured here, **13 frames out of 30 arrived damaged**.

The reference implementation, [saki4510t/UVCCamera][saki], marks such frames in its
native driver and never delivers them:

```c
if (LIKELY(!strmh->hold_bfh_err)) strmh->user_cb(&strmh->frame, strmh->user_ptr);
```

The library this app uses, [UVCAndroid][herohan], is a fork that lost that check — it
silently skips the bad packet and passes the spliced frame on. So the damage is repaired
one layer higher: frames are taken as RGBA, checked for a seam, and only intact ones are
drawn. See [`SeamDetector.java`](app/src/main/java/dev/minendo/scope/SeamDetector.java).

Measured before and after, same camera and scene: **13/30 torn → 0/30**. The cost is
frame rate — around 24 fps shown instead of 30 delivered, which is what the reference
implementation also gives, because it drops the same frames for the same reason.

## What it does not do

Being honest about the gaps, because they are real:

- **No audio.** Video is recorded muted. Microphone permission is deliberately not requested.
- **No zoom, rotation, colour adjustment or image filters.**
- **No IP cameras, ONVIF, cloud upload, motion detection or scheduled capture.** If you
  need those, this is the wrong app.
- **No settings screen.** Resolution is chosen automatically; the tear filter is always on.
- **Not tested with MJPEG cameras.** The camera used for development is uncompressed-only.
  A damaged MJPEG frame looks different — blocks or truncation rather than a sideways
  shift — and the detector may not recognise it. Untested, not known to fail.
- **Tested on exactly one camera** (`1908:2311 "USB2.0 PC CAMERA"`) and one phone
  (Pixel 8 Pro, Android 16). The seam threshold is learned at runtime rather than
  hard-coded, so it should adapt — but that adaptation has not been verified elsewhere.
- **The filter still lets some damage through.** Roughly one frame in several hundred,
  in current testing. Being worked on.
- **Frames above 720p are not filtered** — the per-frame copy costs more than it is worth.
  Such a mode is simply not selected.

## Requirements

- Android 10 or newer
- USB OTG support
- A UVC-compliant camera

## Permissions

One: `CAMERA`. Not for the built-in camera — since Android 14 the system requires it
before it will grant access to a USB video device, and refuses the request with no
prompt if it is missing.

Not requested, on purpose: `INTERNET` (there is nothing to send anywhere),
`RECORD_AUDIO`, and any storage permission — capture goes through `MediaStore`, which
needs none on API 29+.

Five permissions that UVCAndroid declares defensively in its own manifest are removed
during the merge via `tools:node="remove"`. Verified against the built APK with `aapt2`,
not just against the source.

## Building

```bash
git clone https://github.com/fedor655/usb-cam-min
cd usb-cam-min
./gradlew assembleRelease
```

Requires an Android SDK with API 35. Output lands in `app/build/outputs/apk/release/`,
one APK per ABI.

To sign your own build, create `signing.properties` in the project root:

```properties
storeFile=keystore/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Without that file the release build still compiles — it is simply unsigned.

## Licence

[Apache 2.0](LICENSE).

Uses [UVCAndroid][herohan] by herohan, which derives from [UVCCamera][saki] by saki4510t,
both Apache 2.0. The native USB and video decoding is theirs; this project is the
application layer on top.

[saki]: https://github.com/saki4510t/UVCCamera
[herohan]: https://github.com/shiyinghan/UVCAndroid
