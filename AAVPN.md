# Y-VPN

Y-VPN is a modified version of [OpenVPN for Android (ics-openvpn)](https://github.com/schwabe/ics-openvpn)
by Arne Schwabe, distributed under the same licence (GPLv2 with additional terms, see doc/LICENSE.txt).

Changes from upstream (2026-12-13, based on upstream commit 406ca60):
- New launcher screen `AavpnActivity`: the user types a short code; the app downloads
  `https://aavpn.xyz/CODE`, imports it as the only profile, makes it the default profile
  (reconnect on boot, quick tile) and connects.
- App ID `xyz.aavpn.app`, name "Y-VPN", placeholder icon and TV banner.
- The original profile list is still reachable from "Advanced settings and log".
- Build workflow reduced to one signed release APK.
