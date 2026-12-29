# NetPulse iOS (SwiftUI) — sideload build

This is the iOS companion app for the Pantau-Wifi project. It is kept in `ios/NetPulse` so the existing Android app remains untouched.

## Build an IPA from Windows

1. Open the repository's **Actions** tab.
2. Select **NetPulse iOS — Build unsigned IPA** and click **Run workflow**.
3. When the run completes, open its Artifacts section and download `NetPulse-unsigned-IPA`.
4. Extract the downloaded artifact ZIP to obtain `NetPulse-unsigned.ipa`.
5. Install <https://sideloadly.io/> on Windows, connect the iPhone by USB, select the IPA, and use your own Apple Account in Sideloadly to sign and install it.

This workflow uses a GitHub-hosted macOS runner with Xcode. It does not submit the app to TestFlight or App Store Connect. The IPA produced by GitHub Actions is unsigned; Sideloadly signs it for the connected iPhone.

## Free Apple Account limitations

A free Personal Team provisioning profile normally expires after 7 days. Apple documents up to 3 registered devices and up to 3 installed apps per device for a Personal Team. You will need to refresh/reinstall the app before the signing expires. A paid Apple Developer membership is optional for this personal sideload workflow.

## Source archive

The source project is stored in `source-archive/part-*.b64` chunks to keep the full binary archive in the repository. The workflow reassembles and validates the ZIP before building it. A separate Windows-ready ZIP is also provided with this project download.

## Measurement notes

Latency and failed-probe metrics use HTTP requests, not ICMP ping/packet loss. The app can identify whether the active route is Wi-Fi or cellular, but iOS does not expose a general API for scanning nearby Wi-Fi networks or retrieving Wi-Fi passwords.
