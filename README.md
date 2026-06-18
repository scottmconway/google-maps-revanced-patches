# Google Maps Revanced Patches

This is a collection of revanced patches for the Google Maps Android app, along with a magisk module that can be installed to bind mount those patches onto a legitimate Google Maps APK.

For use without root, a modified version of maps with signature spoofing must be used. As of writing (2026-06), such a build has not been released (see [Google Maps Revanced](https://gitlab.com/ReVanced/revanced-patches/-/merge_requests/6944)).

These patches were directly authored by Opus 4.8 via Copilot, and may contain issues. They have been tested on Google Maps version 26.21.03.

## Installation
To use these patches with Magisk, do the following:
* `git clone https://github.com/scottmconway/google-maps-revanced-patches.git && cd google-maps-revanced-patches`
* Download the APK of a compatible version of Google Maps to patch (eg. [26.21.03](https://www.apkmirror.com/apk/google-inc/maps/google-maps-26-21-03-916832833-release/))
* Run `make module APK=/path/to/maps.apk` to build the Magisk module
* Install the module on your device with the Magisk CLI:
  ```sh
  adb push maps-patch-module.zip /sdcard/
  adb shell su -c 'magisk --install-module /sdcard/maps-patch-module.zip'
  adb reboot
  ```
* After rebooting, the patched Google Maps is bind-mounted over the stock install. Verify with:
  ```sh
  adb shell su -c 'ls /data/adb/modules/maps_patch_mount'
  ```
* If the bind mount is not visible, you may need to reboot once more

## Patches
`make module` applies the "Remove sponsored search results" patch, which applies the full ad-removal set below:

### Ad removal
* Remove promoted places - removes promoted/sponsored "square pin" place ads from the map, at every zoom level and during navigation.
* Remove route overview POI ads - removes promoted POIs shown on the map at the route-overview step.
* Remove sponsored result cards - removes sponsored cards from the Maps search-results list.
* Remove Hotels sponsored slot - removes sponsored results in the Hotels search listing.

### UI tweaks
* Hide bottom navigation bar - hides the Explore / You / Contribute bottom bar to enlarge the map.

### Telemetry
* Block navigation logging - stops the app sending `ReportNavigationLogging` telemetry requests.

### Diagnostics - requires a module-debug build
* Allow user certificates - trusts user-installed CAs so the app can be MITM-proxied with tools such as OWASP ZAP.
