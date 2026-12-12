#  Ghostly

> **A modern, minimalist, pure monochrome Android browser engineered for zero-trace browsing, ephemeral memory, and maximum privacy.**

![ss](Screenshot.png)
> Created by **[DangerousAngel](https://github.com/DangerousAngel)** 
---

## Features

- **Pure Monochrome Aesthetic**
- **Zero-Cookie Engine** 
- **Ephemeral In-Memory Sessions**
- **Strict No-Cache Architecture**
- **In-App Isolated VPN (L2TP / PPTP / IPSec)**
- **Expert Network Diagnostics Console**
- **Responsive Settings Dialog**
- **Privacy Headers**
- **Instant Purge**
- **Desktop Version Virtual Mouse & Floating Click Controls**
- **Zero Third-Party Libraries**

---

## Project Architecture

- **Package**: `da.ghostly.com`
- **Minimum SDK**: Android 5.0 (API 21)
- **Target SDK**: Android 14 (API 34)

```
da.ghostly.com/
├── GhostApp.java             # Application entrypoint configuring zero-cookie defaults
├── MainActivity.java         # Core browser controller, navigation, expert diagnostics, and UI state
├── GhostWebView.java         # Ephemeral WebView with privacy header injection
├── GhostWebClient.java       # Custom client handling error states and page lifecycle
├── GhostWebChromeClient.java # Handles progress bars and title updates
├── GhostTab.java             # Ephemeral tab model with error tracking encapsulation
├── GhostSettings.java        # Preference management and search engine provider
├── DesktopCursorController.java # Desktop Version virtual cursor, DOM hit-testing, and fallback context menu
├── VirtualCursorView.java    # Non-intercepting overlay cursor view (pointer-events: none equivalent)
├── SettingsDialog.java       # Responsive dark-mode modal with privacy toggles & VPN controls
├── TabsDialog.java           # Ephemeral tab overview and switcher dialog
└── vpn/
    ├── GhostVpnProfile.java  # Model for in-app isolated VPN configurations
    ├── GhostVpnManager.java  # Persistent profile store, credentials memory, and state manager
    ├── GhostVpnService.java  # Android VpnService restricted exclusively to Ghostly package
    ├── AddVpnDialog.java     # Dialog to configure and add new VPN profiles
    ├── VpnConnectDialog.java # Authentication dialog with remembered/pre-filled credentials
    └── VpnListDialog.java    # Profile list manager with live connection toggles
```

---

## Desktop Version Mode & Browser Constraints

Toggling **Desktop Version** (from the top toolbar icon or `Settings -> Desktop Version`) switches the WebView User-Agent to desktop, displays an on-screen virtual cursor overlay, and reveals a draggable floating control bar with a trackpad, **Left Click**, and **Right Click** controls. Disabling the mode hides all overlay UI and cleans up layout, scroll, touch, and JavaScript cursor state.

- **Synthetic Event Trust (`isTrusted === false`)**: JavaScript-dispatched `PointerEvent` / `MouseEvent` (`button: 2`, `contextmenu`) calls are untrusted and cannot force Android WebView/Chromium to open the native OS context menu. When a site's `contextmenu` handler does not call `preventDefault()`, Ghostly opens an in-app monochrome context menu anchored to the virtual cursor.
- **Cross-Origin `<iframe>` Boundaries**: Same-origin iframes are traversed recursively via `document.elementFromPoint` and offset bounding rects. Cross-origin iframes block DOM inspection and synthetic event dispatch via the Same-Origin Policy (`SecurityError` / null `contentDocument`); **Left Click** still reaches them via trusted native Android `MotionEvent` dispatch, while **Right Click** displays the in-app fallback menu with a cross-origin restriction notice.
- **JavaScript Disabled**: When **Block JavaScript** is enabled in Settings, `evaluateJavascript` does not execute; **Left Click** continues to work via native `MotionEvent`, and **Right Click** falls back immediately to `WebView.HitTestResult` and browser-level actions.

---

## Building & Running

Ensure you have Android SDK 34 installed.

### Using Gradle Wrapper:
```bash
./gradlew assembleDebug
```

### Windows:
```cmd
gradlew.bat assembleDebug
```

The compiled APK will be located at:
```
build/outputs/apk/debug/Ghostly-debug.apk
```

---

## 📄 License

Open source under the Apache 2.0 / MIT License.
