# TAK Lens

Your team's TAK picture inside DJI Goggles 3, while you fly.

It is made for search and rescue teams, volunteer fire departments and anyone else who already runs TAK and
flies FPV: the drone pilot sees where the team is without looking away from the video.

[![A frame from a real flight: unit symbols and a front line drawn over the drone's video in the goggles](docs/flight.jpg)](docs/flight.mp4)

A frame from the goggles' own screen recording of a real flight on 13 December 2026
([15-second clip](docs/flight.mp4)). The units, the front line and the radio traffic are a practice exercise
played by `server/scenario_fob.py`; nobody was really there. Everything else on screen is as flown: the
drone's video, DJI's own readouts, and the overlay on top.

Why a military exercise on a page for search teams? The author is a Marine, and an infantry battalion in the
defence is the busy map he knows how to lay out properly. The overlay draws whatever your TAK server sends:
searchers, vehicles, a command post, a last-seen point. Search and rescue footage will follow.

![The overlay alone: team symbols on the ground where they are, heading tape, radar and chat](docs/hud_1.png)

The second picture is the overlay alone, drawn on a plain background from a recorded flight with a made-up
search scene.

TAK Lens has three parts:

```
 TAK server (a PC)                Android phone or handheld           DJI Goggles 3
 server/takserver.py    Wi-Fi     app/  "TAK Lens"            USB     overlay drawn in the goggles
 CoT over TCP :8088   <------->   TAK client + map          <------>  contacts, tape, radar, chat
 web map       :8098              bridge to the goggles               marks, quick chat, beacon
```

- **Server** (`server/`): a small TAK server in Python (standard library only) with a live web map. It speaks
  plain Cursor-on-Target XML over TCP, the same input ATAK, WinTAK and iTAK use for a TCP server.
  You can also point the app at a TAK server you already run, if it accepts plain TCP.
- **App** (`app/`): an Android app. It joins the TAK server, shows a USGS satellite map with everyone on it, and
  feeds the goggles over a USB cable. It also sends the drone's own position to the team.
- **Goggles overlay**: military-style (MIL-STD-2525 shaped) symbols drawn on the ground where each contact
  is, with name and distance; a heading tape with a dot for each contact's bearing; a small radar; arrows
  for contacts off screen; the team chat; and a menu to drop a marker where you are looking, send a canned
  chat line or switch an emergency beacon on.

![Dropping a marker from the goggles](docs/hud_2.png)

![The app's map](docs/app_map.png)

## What you need

- DJI Goggles 3 on firmware **01.00.1300** or **01.00.1600**. On any other firmware the app sends only a read-only
  version query, then stops without changing anything.
- A drone that flies with those goggles and has a GPS fix (the overlay needs the drone's position).
- An Android device (Android 8 or newer) with a USB port that can power and talk to the goggles.
- A PC with Python 3.11 or newer for the server. It has been run on Windows only.
- All of it on one network you trust: the link to the server has no encryption and no login.

See **[INSTALL.md](INSTALL.md)** for the steps.

## What it does to your goggles

Pressing **START GOGGLES HUD** in the app, and confirming the dialog, does this over USB:

1. Sends the goggles the same root command DJI's own PC tool uses. It lasts until the goggles restart.
2. Switches SELinux to permissive, after checking the running kernel against a table of known ones. On a
   kernel it does not know it writes nothing and stops.
3. Copies its files to `/data/local/tmp/taklens` on the goggles.
4. Restarts DJI's glasses service once, so it can read the drone's position (the screen blinks).
5. Beeps 10 times, then draws the overlay for 20 minutes or until you press **STOP GOGGLES HUD**.

Nothing is written to the firmware. Restarting the goggles puts everything back.

## Status, said plainly

This is one person's hobby build. Read these before you rely on it for anything.

- Flown for real a handful of times, by one pilot, on one set of goggles, one drone and one Android device.
- **Not yet tried with a real ATAK, WinTAK or iTAK client.** The server and app follow the published CoT
  format and pass their own tests (125 server checks, 49 app checks), but that is not the same thing.
- With about 45 contacts the overlay ran at 26 to 29 frames a second in the air, and 50 on the ground. The
  drone's video underneath is not slowed; the symbols update less smoothly.
- The goggles hold the 48 most relevant contacts (alerts first, then nearest). The app's map shows all.
- Contacts are drawn at the height of the take-off spot. A contact's altitude is not used yet.
- The link to the goggles lives while the app is on screen.
- Plain TCP only. No TLS, no certificates, no login.
- **The overlay can be wrong or late. Fly by DJI's view, and follow the flying rules where you are.**

## What is in this repository

- `server/`: full source, tests and the web map. See [server/README.md](server/README.md).
- `app/`: full source of the Android app and its PC tests. A build from this source has the map and the
  server link but not the overlay; the overlay files come only in the released APK. Building needs the Android
  SDK (platform 34) and a JDK.
- The goggles overlay itself is built on the renderer of [G3AR](https://github.com/hambats/g3ar)'s current
  version and comes compiled inside the APK. Its source is not in this repository.
- The APK is on this repository's Releases page. Building `app/` from source gives you the app without the
  overlay files.

## Licence

The server, the app and the documents are open source under the [MIT licence](LICENSE). The compiled overlay
inside the APK is free to use and to pass on unchanged, but it is not open source: see
[OVERLAY-TERMS.md](OVERLAY-TERMS.md).

## Related work

TAK Lens is not the first to put team positions over a drone's view. As far as a search in December 2026
could find, it is the first public project that draws them inside DJI Goggles 3 themselves.

- **ATAK UAS Tool** draws map items into live drone video, FPV included, on the ATAK phone or tablet. See
  the [TAK Syndicate's UAS page](https://www.thetaksyndicate.org/uas/). This is the same idea on a
  different screen, and it came first.
- **[INAV's OSD HUD with ESP32 radar](https://github.com/iNavFlight/inav/wiki/OSD-Hud-and-ESP32-radars)**
  and its successor **[FormationFlight](https://github.com/b14ckyy/FormationFlight)** draw other aircraft at
  their place in the FPV view. They are the hobby ancestors of markers anchored to the ground.
- **[VC-HUD](https://github.com/VCWG/VC-HUD)** and **[omni-HUD](https://github.com/engindearing-projects/omni-HUD)**
  are ATAK plugins that send TAK markers to a head-worn display.

## Not affiliated

TAK Lens is not made, endorsed or supported by DJI or by the TAK Product Center. "DJI" and "TAK" belong to
their owners. You use it at your own risk.
