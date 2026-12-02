# FabricLink installation and user guide

FabricLink is the client for FancyWAN SD-WAN. Enter your enterprise code and account, and connect to your company network with one click.

Before you start, get the following from your IT team or FancyWAN:
- your **enterprise code**;
- your **VPN username and password**;
- the **installer** for your system.

## 1. Requirements

| System | Requirement |
|---|---|
| Windows | Windows 10 / 11, 64-bit; administrator rights to install |
| macOS | macOS 13 or later, Apple silicon or Intel; administrator password to install |
| Android | Android 8.0 or later |

If another VPN client is installed, disconnect it while you use FabricLink.

## 2. Install

### Windows

1. Run `FabricLink_<version>_x64-setup.exe`.
2. If "Windows protected your PC" appears, click **More info → Run anyway**.
3. Click **Yes** at the User Account Control prompt, then follow the installer.

After installation:
- FabricLink is in the Start menu;
- the **FabricLink Service** system service starts automatically;
- if OpenVPN is not installed yet, the installer also adds the official OpenVPN component.

> IT teams can deploy the signing certificate (`desktop/app/src-tauri/windows/fabriclink-signing.crt`) by Group Policy to "Trusted Root Certification Authorities" and "Trusted Publishers". With the certificate deployed, the installer shows FancyWAN as the publisher and the warning above no longer appears.

### macOS

1. Open `FabricLink-<version>.pkg`.
2. If macOS says it cannot verify the developer, either:
   - Control-click the pkg in Finder and choose **Open**; or
   - open **System Settings → Privacy & Security** and click **Open Anyway** near the bottom.
3. Enter your administrator password when asked.

After installation, FabricLink is in Applications.

### Android

1. Open `FabricLink-<version>.apk`.
2. If Android blocks the installation, allow your file manager or browser to **install unknown apps**.
3. The FabricLink icon appears on the home screen.

## 3. First use

1. Open FabricLink, enter your **enterprise code**, and continue.
2. Enter your **VPN username and password**, and finish.
3. Choose a node on the Connect page and click **Connect**.
   - **Android**: the first connection asks for permission to show notifications, then for permission to set up a VPN. Allow both.
   - **macOS**: the first connection may ask whether FabricLink can use the keychain. Choose **Always Allow**.
4. When the status shows **Connected securely**, you are on the company network. The Connect page shows connected time, tunnel IP, and live traffic rates.

Your password is stored in the system keychain (Windows Credential Manager, macOS Keychain, Android Keystore). You do not need to enter it again.

## 4. Everyday use

- **Connect / disconnect**:
  - use the Connect page;
  - on a computer, you can also use the FabricLink icon in the system tray (Windows) or menu bar (macOS);
  - on Android, you can also use **Disconnect** in the notification.
- **Closing the window**: on a computer, FabricLink keeps running in the tray or menu bar and stays connected. To quit completely, choose **Quit** from the tray or menu-bar menu.
- **Network changes**: after a network drop, a Wi-Fi change, or a switch to mobile data, FabricLink reconnects automatically. While it does, the status shows **Reconnecting…**.
- **Connect automatically**:
  - on a computer, turn on **Connect automatically after login** in Settings;
  - on Android, open **Always-on VPN** in Settings and turn on **Always-on VPN** for FabricLink in the system settings.
- **One device per account on a node**: a node lets one VPN account connect from one device at a time; the device that connects last pushes the other one off.
  - If the account is already connected to the node on another device, **Connect** first asks "This account is connected to this node on <device>". **Connect anyway** disconnects the other device.
  - If another device pushes this one off, FabricLink shows "This account connected to this node on <device>; this device was disconnected" and does not reconnect, so the two devices don't keep pushing each other off.
  - Both messages need usage statistics to be on for your company (see section 9).
- **Switch account**: Settings → Account → Switch account. Your enterprise code and nodes stay the same; only the VPN username and password change.
- **Sign out of the enterprise**: Settings → Sign out of enterprise. You return to the enterprise-code page, and the saved password is deleted.
- **Language and dark mode**: both follow your system settings.

## 5. Diagnostics

The Diagnostics page can check your network:
- **DNS lookup**: query through the system resolver, the tunnel DNS, or both side by side;
- **Ping**;
- **Traceroute**.

Each result shows whether it went **via the VPN tunnel** or **via the local network**.

## 6. Troubleshooting

| Message or symptom | What to do |
|---|---|
| "No enterprise with this code" | Check the enterprise code. If it is correct, contact your IT team. |
| "Too many attempts from this network" | Too many wrong enterprise codes were tried from your network, so it is temporarily limited. Try again after the time shown, or ask your IT team to contact FancyWAN to lift the limit. |
| "The server rejected the username or password" | Go to Settings → Account → Switch account and enter the password again. FabricLink does not keep retrying a wrong password. |
| "The server's certificate isn't trusted" | Check that the computer's date and time are correct. Turn off any system proxy, traffic inspector, or security software that inspects HTTPS, then try again. |
| Connected, but internal addresses don't work | Disconnect and connect again. If that doesn't help, run a DNS lookup and a ping to the address on the Diagnostics page, and send screenshots to your IT team. |
| "This account is connected to this node on <device>" | The same account is using this node on another device. Choose another node, or disconnect on that device first; **Connect anyway** disconnects that device. |
| Reconnecting right after a disconnect is slow | It can take about 40 seconds. This is normal. |

## 7. Collecting logs

Send your IT team the time the problem happened, screenshots, and the logs below. Logs do not contain passwords.

- **In-app log**: Logs page → Copy all (every system).
- **Windows**:
  - `C:\ProgramData\FabricLink\logs\service.log`
  - `%LOCALAPPDATA%\FabricLink\app.log`
- **macOS**:
  - `/Library/Logs/FabricLink/service.log`
  - `~/Library/Logs/FabricLink/app.log`

The **Details** link next to an error message shows technical information. Include a screenshot of it too.

## 8. Uninstall

- **Windows**: Settings → Apps → FabricLink → Uninstall. If FabricLink installed the OpenVPN component, it is removed too.
- **macOS**: in Terminal, run `sudo /Library/FabricLink/uninstall.sh`. The saved password stays in the keychain; you can delete it in Keychain Access.
- **Android**: long-press the icon → Uninstall.

## 9. Usage statistics

If your company turns on usage statistics, FabricLink reports the following to the FabricLink server while the VPN is connected, so your IT team and FancyWAN can see who is online and how much traffic is used:

- enterprise code and VPN username;
- device name (computer name or phone model), operating system and version, FabricLink version;
- start and end time of each connection, the node, and the tunnel IP;
- upload and download traffic and peak rates per minute;
- a hash of the system identifier (Windows MachineGuid, Mac hardware UUID, Android ANDROID_ID) together with the server address, enterprise code and VPN username. The identifier itself is never sent.

The same computer or phone with the same VPN account stays one device in the admin console, even after FabricLink is uninstalled and reinstalled; another VPN account counts as another device.

FabricLink never reports which sites or addresses you visit, or any content. The server records your public IP address when a report arrives. Your company decides whether statistics are on in the FabricLink admin console.

## 10. Open-source licences

FabricLink uses open-source components such as OpenVPN. Licence files are in:
- **Windows**: `C:\Program Files\FabricLink\licenses\`
- **macOS**: `/Library/FabricLink/licenses/`
- **Android**: inside the app package
