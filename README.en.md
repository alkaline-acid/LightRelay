# LightRelay

[简体中文](README.md) · English

Transfer files between two devices using animated QR codes, without Wi-Fi, Bluetooth, or a USB connection. LightRelay uses a Material 3 Expressive interface and supports files, media, clipboard content, folders, and Android app packages.

## Download

Download the APK from [GitHub Releases](https://github.com/alkaline-acid/LightRelay/releases/latest). Requires Android 8.0 (API 26) or later.

## Usage

1. On the receiving device, open Receive, select the same mode as the sender (black and white or color), and start the camera. You can pause or resume scanning, switch cameras, reset the view, or clear progress.
2. On the sending device, select the content, choose a mode, and start playback.
3. Fill as much of the camera preview as possible with the code while keeping the white border visible. When the transfer finishes, you can save the file, copy the text, or install the app. Black-and-white mode checks file integrity with SHA-256.
4. Pausing playback freezes the current frame. In color mode, use Full Screen to enlarge the code, then exit full screen or press Android's Back button to return. The receiver can pause independently or reopen the receive screen and resume scanning. Clear the receiver's progress before switching to a different transfer.

| Input | What is sent |
| --- | --- |
| Files | A single file keeps its original name. Multiple files are packed into a ZIP. |
| Media | Local images, videos, and audio with their original bytes intact. |
| Clipboard | UTF-8 text or a file from a readable content URI in the clipboard. |
| Folders | A ZIP that preserves the directory tree and empty folders. |
| Apps | Installed apps with launcher entries, sent as APKs or split APK bundles (APKS). Android asks for confirmation before installation. |

App transfers contain only installation packages. Split APK installation depends on the receiving device's architecture, Android version, app signature, and required splits. The Android system picker controls which folders can be selected.

Black-and-white transfers support up to 128 MiB per transfer. Color mode supports files up to 31 MiB, subject to the encoded payload limit including compression overhead. The default playback rates are 5 FPS for black and white and 10 FPS for color. Color throughput depends on lighting, camera resolution, display size, and Android System WebView capabilities.

## High-speed CIMBAR transfer

Color mode uses CIMBAR and defaults to mode B. Choose content and start playback to begin encoding. On the receiving device, select color mode and start the camera to detect any of the four CIMBAR modes automatically.

| Mode | Frame size | Approximate fountain data per frame | Use case |
| --- | --- | ---: | --- |
| B | 1024×1024 | 7,428 B | Default balance of speed and readability |
| Bu | 736×637 | 3,204 B | Lower resolution and smaller displays |
| Bm | 1024×720 | 5,076 B | Rectangular frame |
| 4C | 1024×1024 | 7,440 B | Compatibility with older CIMBAR encoders |

These estimates use libcimbar v0.6.9 parameters and account for error correction and fountain block headers. Actual throughput also depends on compression, redundancy, focus, display, and the decoding device.

Color mode runs the AirScan-QR web interface and official libcimbar v0.6.9 WebAssembly in a local Android WebView. Pausing keeps the decoder state. Reopening the receive screen replays frames saved on the device so you can resume scanning the same stream. Clear progress before switching streams. The sender's frame counter shows how many frames the screen has played. Use black-and-white mode on devices with limited WebView or WebGL support.

Black-and-white mode writes each received block directly to its numbered offset and accepts later blocks even when earlier ones are missing. It briefly buffers frames received before the file header and retries cached recovery frames as new data arrives. Both devices can keep the active transfer and resume with the same item after reopening the transfer screen.

## Transfer formats

LightRelay draws on OneSend for dynamic optical transfer and AirScan-QR for high-density color codes, redundant transmission, and playback controls. Black-and-white mode uses LRQ. Color mode uses CIMBAR with fountain codes and can exchange data with AirScan-QR.

- The black-and-white LRQ1 format remains compatible with earlier LightRelay versions.
- Data packets include a transfer ID, block number, and CRC32. Control packets carry the file name, size, type, and SHA-256 digest. The receiver writes blocks by offset, deduplicates them, and enables export after verifying the complete file. File names and contents are encoded in plaintext. SHA-256 checks integrity.
- LightRelay uses ZXing 3.5.3. See the license and notices in [third_party](third_party/).

## Upstream projects and third-party licenses

- [AirScan-QR](https://github.com/topcss/AirScan-QR) by Jack/topcss provides the basis for the color-mode web interface. See the [MIT license](third_party/cimbar/MIT-AirScan-QR.txt).
- [libcimbar v0.6.9](https://github.com/sz3/libcimbar/tree/v0.6.9) provides the CIMBAR codec. See the [MPL 2.0 license](third_party/cimbar/MPL-2.0.txt) and [source and release links](third_party/cimbar/NOTICE.txt).
- [ZXing](https://github.com/zxing/zxing) provides QR encoding and decoding. See the [Apache 2.0 license](third_party/LICENSE.txt) and [notices](third_party/NOTICE.txt).
