# NetPulse iOS — Windows + Codemagic + Sideloadly

The iOS SwiftUI project is stored under `ios/NetPulse/source-archive`. It is separate from the existing Android source under `app/`.

## Why the iOS build was moved out of GitHub Actions

The GitHub Actions iOS job repeatedly ended before any Xcode step ran. Its job was cancelled while waiting for a GitHub-hosted macOS runner to be allocated. The Linux source-archive validation passed. This is a hosted runner allocation/capacity issue, not a Swift compile error.

GitHub Actions now runs only the Linux source validation. The actual Xcode build is configured in the root `codemagic.yaml`, using Codemagic's macOS M2 build machine.

## Build the unsigned IPA

1. Sign up at <https://codemagic.io/> using the GitHub account that can access this repository.
2. In Codemagic, add application/repository `rubawaluyoj/Pantau-Wifi-Fix`.
3. Select branch `main`.
4. Choose the option to use configuration from `codemagic.yaml` and scan/check the configuration.
5. Select workflow `netpulse-ios-sideload` and start a build.
6. When it succeeds, open the build's Artifacts section and download `NetPulse-unsigned.ipa`.

The workflow builds with Xcode using code signing disabled, then packages the app into an IPA. It does not upload to TestFlight or App Store Connect. Codemagic's individual Free plan currently includes 250 macOS M2 build minutes per month; additional usage may be billable if billing is enabled.

## Install on iPhone from Windows

1. Install Sideloadly from <https://sideloadly.io/>.
2. Connect the iPhone to the Windows PC by USB and trust the computer on the iPhone.
3. Select the downloaded `NetPulse-unsigned.ipa` in Sideloadly.
4. Enter your own Apple Account in Sideloadly so it can sign the app for your iPhone, then click Start.
5. Follow the Developer Mode/trust prompts on the iPhone if iOS requests them.

An unsigned IPA is not directly installable: Sideloadly must sign it for the target device. A free Apple account has short-lived signing and app-count limitations; refresh the installation when its signing profile expires.

## Source archive

The source archive is split into base64 text files because GitHub's contents API is text-oriented. Both GitHub Actions and Codemagic reassemble and validate the archive before use.

## Measurement notes

The current prototype measures HTTP latency/jitter and successful/failed HTTP probes. It does not perform ICMP ping or true ICMP packet-loss tests. iOS does not expose a general API for scanning all nearby Wi-Fi networks or retrieving Wi-Fi passwords.
