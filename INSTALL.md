# Installing TAK Lens

About 15 minutes. You need the things listed under "What you need" in the [README](README.md): the goggles on
supported firmware, a GPS drone, an Android 8+ device that can act as a USB host, a USB-C data cable, Python
3.11+ on a Windows PC, and one network you trust.

## 1. Start the server on the PC

```powershell
cd server
python takserver.py --sim
```

- Open <http://127.0.0.1:8098/> in a browser. You should see a map with six units moving around.
  `--sim` adds those; leave it off for a real team.
- To put the practice units where you are: `python takserver.py --sim --center=LAT,LON`.
- The first run may bring up a Windows Firewall prompt. Allow Python on private networks, or nothing
  else can connect.
- The server prints a `LAN` line with its address when it starts; use that, or run `ipconfig`.

## 2. Install the app on the Android device

Copy `taklens.apk` from the release to the device and open it, or with adb:

```powershell
adb install -r taklens.apk
```

Android will ask you to allow installing apps from that source. The adb route needs USB debugging switched
on in the device's developer options.

The app's map needs an internet connection for its imagery. Without one it shows a plain grid, and
everything else still works.

## 3. Join the server

1. Put the Android device on the same Wi-Fi as the PC.
2. Open **TAK Lens**. In **TAK SERVER** replace the example with your PC's address and always add the port,
   like `192.168.1.10:8088`. Without a port the app tries 8087, which is not this server's.
3. Set your callsign in the field below it, then press **CONNECT**.
4. The status line turns green: `Server: linked`. The practice units appear on the app's map, and the
   web map's client list shows your callsign.

## 4. Start the overlay in the goggles

1. Switch on the drone and the goggles and wait for video and a GPS fix.
2. Plug the goggles' USB-C port into the Android device with a cable that carries data, not a charge-only one.
3. Press **START GOGGLES HUD**. Read the dialog: it says what will be done to the goggles. Press **Start**.
   Android asks for permission to use the USB device, and may ask a second time after the goggles reconnect.
4. The goggles' screen blinks once, then you hear 10 beeps, then the overlay appears. It runs for 20 minutes,
   then DJI's normal screen returns. Press **START GOGGLES HUD** again for another 20.
5. Keep the app on screen. The link to the goggles stops when the app goes to the background.

To stop: **STOP GOGGLES HUD**, then confirm with **Stop HUD**. DJI's normal screen comes back. Restarting the
goggles also puts DJI's software back as it was.

## 5. In the goggles

- **One short press** of the controller's start/stop button drops a marker where you are looking.
  Press once only. On DJI controllers a double press in Manual mode stops the motors.
- Push the goggles' 5-way button to the **left** to open the menu: mark a spot, a hostile or a friendly;
  send a quick chat line; switch the emergency beacon on or off; DETAIL hides small units; STYLE switches
  between the full look and a lighter outline-only look.
- Marks, chat and the beacon go to the server and to everyone on it.

## 6. Add other TAK clients (not yet tried with real clients)

Use the PC's address, port **8088**, protocol **TCP** (streaming, no SSL).

- ATAK: Settings > Network Preferences > Manage Server Connections > Add. Address = the PC, port 8088,
  protocol TCP (under Advanced Options), no authentication. Menu names differ between ATAK versions.
- WinTAK: Settings > Network Preferences > Manage Server Connections > Add, protocol TCP.

If this works or fails for you, please open an issue and say which client and version.

## If something goes wrong

| What you see | What to do |
|---|---|
| `Server:` stays amber | Check the address and port, that both are on the same network, and the Windows Firewall prompt from step 1 |
| The log says `firmware ... is not on the verified list: not unlocking` | Your goggles' firmware is not 01.00.1300 or 01.00.1600. Only a read-only version query was sent; nothing was changed. TAK Lens does not work on it |
| The log says the kernel is not in the verified table | Same: nothing was written, and it will not start |
| No beeps after Start | Unplug and replug the USB cable, press START again. Restart the goggles if it repeats |
| Overlay is up but no contacts | Check `Server: linked` in the app, and that the drone has a GPS fix (`Drone: GPS ok`) |
| Another overlay program is running on the goggles | Only one can draw at a time. Stop it, or restart the goggles |

## Removing it

Restart the goggles: the root access and the overlay are gone, and DJI's software is as it was. The files
left in `/data/local/tmp/taklens` do nothing by themselves. Uninstall the app from the Android device as
usual.
