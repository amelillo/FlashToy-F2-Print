# FlashToy-F2 Print

Unofficial Android app to print on the FlashToy F2 thermal printer. Android 9 or later.

<img width="2100" height="1400" alt="test_print" src="https://github.com/user-attachments/assets/1dade670-53e5-4e53-b996-812011480ae0" />


## Install
Open the Actions tab, pick the latest "Build APK" run and download `f2-print-apk`.
Unzip it on the phone and install the APK. Before installing a newer build, uninstall
the old one (each build is signed with a different debug key).

## First use
1. Pair `FlashToy-F2-XXXX` (not the `_BLE` one) in Android's Bluetooth settings. Sometimes pairing is not needed and the printer will be found automatically.
2. In the app, import `sbox.json`, the byte table the printer expects. It is not included here.
   It comes from https://github.com/kmakkar20213/f2print (no license stated).

## Protocol (tested with firmware V1.12)
Classic Bluetooth serial port; 576 dots wide; `GS v 0` raster, black = 1, each byte
passed through the table; `10 FF F1 01` to start, `10 FF F1 45` to stop.
