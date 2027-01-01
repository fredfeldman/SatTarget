# SatTarget

Android app for aiming a satellite dish. It draws the geostationary satellites over the live
camera picture, so you can see where each one is and whether a tree or roof is in the way.

## Use
1. Allow camera and location. Location can also be typed in.
2. Tap **Satellite** and choose one. You can also type a position such as `19.2E` or `101W`.
3. Tap **Align** and drag the overlay until the Sun marker sits on the real Sun, then tap **Done**.
   Do this a few steps away from the dish. A phone compass alone is often 10Â° off, and neighbouring
   satellites are only 2-3Â° apart. Align again every few minutes, because the gyroscope drifts.
4. Follow the arrow until the + turns green. Pinch to zoom.
5. Set the dish to the azimuth, elevation and LNB skew shown, then peak it with a signal meter.

LNB skew is for linear polarisation. Positive is clockwise, seen from behind the dish and facing
the satellite. On an offset dish, the face sits more upright than the elevation shown: use the
scale on the dish mount.

## Build
    powershell -ExecutionPolicy Bypass -File .\build.ps1

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Satellite list
Edit `app/src/main/assets/satellites.csv`. Its header says which entries have been checked.


## License
Copyright (C) 2027 fredfeldman

SatTarget is free software: you can redistribute it and/or modify it under the terms of the GNU
General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version.

It is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See [LICENSE](LICENSE)
for the full terms.

SPDX-License-Identifier: GPL-3.0-or-later
