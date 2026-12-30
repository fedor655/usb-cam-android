# USB Cam

> К сожалению, этого описания пока нет на русском. Его можно перевести самостоятельно, например встроенным переводчиком браузера.

A minimal Android viewer for USB (UVC) cameras and endoscopes. Live preview, stills,
video. No ads, no analytics, no network access at all.

It exists because the popular apps in this niche are mostly advertising with a camera
attached, and because they share a defect worth fixing properly: on a cheap endoscope
at 640×480 they show frames that were damaged in transit over USB.

## What it does

- Live preview from any UVC camera over USB OTG
- Stills to `Pictures/UsbCam`, video to `Movies/UsbCam` — both visible in the gallery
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

[UVCAndroid][herohan] is a fork that lost that check — it notices the bad packet, skips
it, and passes the spliced frame on as if nothing happened. Everything needed to know
better is present at that point: `libusb` reports the packet status directly.

So the fix belongs there, not in the app. This project uses a
[patched build of UVCAndroid][fork] that restores the check: a per-frame error flag set
on a failed isochronous packet, a header with the error bit, a bogus header length or a
buffer overflow, and a delivery thread that discards any frame carrying it.

Measured on the development camera: **13 of 30 displayed frames torn before, 0 of 32
after**, with about 8% of frames discarded as damaged.

An earlier version of this app detected the seam in the picture instead, by looking for
a column boundary that stepped far harder than any real edge. It worked, but it depended
on the scene: point the camera at a blank wall and the same damage leaves no visible
seam to find, so damage slipped through - and a sharp vertical edge in the picture was
sometimes mistaken for damage. Reading the USB packet status has neither problem.

## What it does not do

Being honest about the gaps, because they are real:

- **No audio.** Video is recorded muted. Microphone permission is deliberately not requested.
- **No zoom, rotation, colour adjustment or image filters.**
- **No IP cameras, ONVIF, cloud upload, motion detection or scheduled capture.** If you
  need those, this is the wrong app.
- **No settings screen.** Resolution is chosen automatically; the tear filter is always on.
- **Tested on exactly one camera** (`1908:2311 "USB2.0 PC CAMERA"`) and one phone
  (Pixel 8 Pro, Android 16). The damaged-frame check works from USB packet status rather
  than image content, so it does not depend on the camera or the scene — but that has
  not been verified on other hardware.
- **Frame rate follows the camera.** On the development camera it ranges from about
  10 fps in dim light to near 30 in good light: the sensor lengthens exposure when it
  is dark. Discarded frames reduce it further, by the damage rate.
- **Modes above 720p are not selected** — the per-frame copy into a Bitmap costs more
  than it is worth.

## Icon

A lens mark: dark pupil, light ring, dark surround, on amber. Flat on purpose - it is
legible at launcher size, which the more detailed drafts were not. Shipped as an
adaptive icon, so it takes whatever mask the launcher applies, with a monochrome layer
for themed icons.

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
git clone https://github.com/fedor655/usb-cam-android
cd usb-cam-android
./gradlew assembleRelease
```

Requires an Android SDK with API 35. Output lands in `app/build/outputs/apk/release/`,
one APK per ABI.

`app/libs/uvccamera-patched.aar` is a prebuilt copy of the patched library, committed so
that a clone builds without an NDK. To rebuild it yourself:

```bash
git clone -b restore-damaged-frame-check https://github.com/fedor655/UVCAndroid
cd UVCAndroid && ./gradlew :libuvccamera:assembleRelease
cp libuvccamera/build/outputs/aar/libuvccamera-release.aar \
   ../usb-cam-android/app/libs/uvccamera-patched.aar
```

That needs NDK 27 and CMake 3.22, and takes a few minutes.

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

Uses a [patched build][fork] of [UVCAndroid][herohan] by shiyinghan, which derives from
[UVCCamera][saki] by saki4510t, both Apache 2.0. The native USB and video decoding is
theirs; this project is the application layer on top, plus the restored frame check.

[saki]: https://github.com/saki4510t/UVCCamera
[herohan]: https://github.com/shiyinghan/UVCAndroid
[fork]: https://github.com/fedor655/UVCAndroid/tree/restore-damaged-frame-check
