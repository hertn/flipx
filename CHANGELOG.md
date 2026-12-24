# Changelog

## 1.1.1 - 2026-12-25

- When connecting fails, FlipX tries again by itself, up to 4 times, before asking you to tap.
- Connects as soon as you turn Bluetooth on.
- Android asks to join the camera's Wi-Fi less often after a failed try.
- A connection that is closing can no longer cut off the new one.

## 1.1.0 - 2026-12-10

- Turn the camera upright for a portrait: the picture turns the right way and the settings and buttons turn with it (settings on top, buttons at the bottom).
- Drag the focus box where you want it; the camera focuses where you let go.
- Shows the shutter speed the camera picked.
- The picture fills the full screen height, sits beside the settings instead of under them, and stays clear of the phone's camera notch whichever way the phone is turned.
- A soft blurred copy of the picture fills the space around it instead of flat black.
- After you pick a setting, the new value shows right away while the camera changes.
- Stop only appears in the menu while connected. The menu shows just the version.

## 1.0.4 - 2026-12-09

- Clearer pairing steps that work for everyone (no more steps written for one setup).
- The photo viewer no longer promises a wait time it doesn't keep.

## 1.0.3 - 2026-12-09

- No longer saves a copy of the first live view picture each time it connects.

## 1.0.2 - 2026-12-09

- New app ID (app.flipx). This installs as a new app: uninstall the old one, then pair the camera again.

## 1.0.1 - 2026-12-09

- New name: FlipX (was Selfie Mirror).
- The debug log no longer shows on screen.

## 1.0.0 - 2026-12-09

First public release.

- Live view from a Fujifilm X-T3 over Wi-Fi, full screen in landscape, with the shutter, self-timer (3 s, 10 s) and tap to focus.
- Change aperture, ISO, exposure compensation, white balance and film simulation from the phone.
- Browse the photos on the camera's card.
- Volume keys and Bluetooth selfie remotes fire the shutter.
- In M mode the exposure row says "M mode" (the camera doesn't share exposure compensation there) instead of a blank, and the app no longer changes it blind.
- New app icon.
- Check for updates in the menu, with the version and build number. New versions install from GitHub releases.
