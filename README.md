<p align="center"><img src="docs/icon.png" alt="FlipX icon" width="96" height="96"></p>

<h1 align="center">FlipX</h1>

<p align="center"><b>A flip screen for Fujifilm X cameras that don't have one: put an old Android phone in the hot shoe and see yourself while you shoot.</b></p>

<p align="center">
  <a href="https://hertn.github.io/flipx/"><img src="https://img.shields.io/badge/website-open-2ea44f?style=flat&amp;labelColor=15181e" alt="Website"></a>
  <a href="https://github.com/hertn/flipx/releases/latest"><img src="https://img.shields.io/github/v/release/hertn/flipx?style=flat&amp;labelColor=15181e" alt="Latest release"></a>
  <img src="https://img.shields.io/badge/Android-9%2B-3ddc84?style=flat&amp;labelColor=15181e" alt="Android 9 or later">
  <a href="https://github.com/hertn/flipx/blob/main/LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue?style=flat&amp;labelColor=15181e" alt="License: MIT"></a>
  <a href="https://ko-fi.com/hertn"><img src="https://img.shields.io/badge/support-%E2%9D%A4%20Ko--fi-ff5e5b?style=flat&amp;labelColor=15181e&amp;logo=kofi&amp;logoColor=white" alt="Support on Ko-fi"></a>
</p>

Mount a phone in the camera's hot shoe, facing you. FlipX shows the camera's live view full screen, the right way round, with a big shutter button. No HDMI dongle or USB cable: it talks to the camera over Bluetooth and Wi-Fi, like Fujifilm's own app.

<p align="center"><img src="docs/screenshots/live.jpg" alt="FlipX live view of a Christmas tree with the camera settings on the left and the shutter on the right" width="820"></p>
<p align="center"><img src="docs/screenshots/film.jpg" alt="The film simulation picker open over the live view" width="400"></p>

## Features

- **Live view, full screen.** Landscape, framed like the camera's own screen. Turn the camera upright and the picture and controls turn with it.
- **Shutter and self-timer.** Tap the shutter, or set a 3 s or 10 s timer in the menu.
- **Tap or drag to focus.** Tap the picture, or drag the focus box; the camera focuses where you let go.
- **Camera settings from the phone.** Aperture, ISO, exposure compensation, white balance and film simulation, each in a picker with full names. The shutter speed the camera picked is shown too.
- **Your photos.** Open the photos on the camera's card right in the app.
- **Remote shutter.** Volume keys or a Bluetooth selfie remote take the picture.
- **Updates in the app.** The menu shows the version and checks GitHub for a new one.

## Cameras

Built and tested with a **Fujifilm X-T3** on a Galaxy A20e (Android 11). Other Fujifilm cameras that work with Fujifilm's remote app may work, but are untested.

Good to know:
- Exposure compensation can't be read or set from the phone in M mode (shutter speed and aperture both set by hand). Put either one on A.
- Aperture can only be set from the phone when the lens aperture ring is on A.
- Face and eye detection and the AF mode are set on the camera.

## Install

1. On the phone, download `FlipX-x.y.z.apk` from [Releases](https://github.com/hertn/flipx/releases/latest) and open it.
2. Allow your browser to install apps when Android asks.
3. Later updates: open the menu (the button above the shutter) and tap **Check for updates**.

## First connection

1. Turn on Bluetooth pairing on the camera (Network/USB setting › Bluetooth Settings › Pairing Registration).
2. Open FlipX and pick the camera when Android asks.
3. Tap **Connect** when Android asks to join the camera's Wi-Fi.

If Fujifilm's own app (XApp or Camera Remote) is on the same phone, close it first: it holds on to the camera.

## Build

Open the project in Android Studio, or run `./gradlew assembleRelease`. No libraries beyond Android itself.

## Thanks

The Wi-Fi protocol follows [libfuji](https://github.com/petabyt/libfuji) by Daniel Cook (MIT, see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)). The Bluetooth start-up sequence follows [openFuji](https://github.com/Renato-Silva/openFuji). Not affiliated with Fujifilm.

## Support

FlipX is free, with no ads and no tracking. If it's useful to you, you can [buy me a coffee on Ko-fi](https://ko-fi.com/hertn).
