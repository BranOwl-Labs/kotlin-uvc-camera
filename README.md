# kotlin-uvc-camera

100% pure-Kotlin Android USB Video Class (UVC 1.0 / 1.1 / 1.5) camera library — powered by [`BranOwl-Labs/android-usb-iso`](https://github.com/BranOwl-Labs/android-usb-iso) for **16 KB page-size native** Isochronous transfers and Android's built-in `bulkTransfer` for Bulk cameras.

## Highlights
- **16 KB page-size compliant by construction:** Zero `libuvc.so`, `libusb100.so`, or `libjpeg-turbo1500.so`. Total native footprint via `android-usb-iso` is ~150 KB.
- **Zero-starvation 2-thread pipeline:** Urgent-priority USB ISO reader publishes complete frames into a 1-slot conflating mailbox while a separate decoder thread handles MJPEG/YUYV decoding so JPEG decode never starves the 16 ms xHCI URB ring.
- **Real webcam quirk handling:**
  - USB 2.0 high-bandwidth `wMaxPacketSize` multiplier (`1024 × 3 = 3072 B`).
  - `VS_PROBE` `GET_CUR` seeding + `34 B ↔ 26 B` stall fallback + bogus `dwMaxPayloadTransferSize` guard.
  - Automatic standard Annex K JPEG Huffman (`DHT`, `FF C4`) injection for inexpensive MJPEG cameras that omit DHT headers.
  - Strict `altSetting == 0` ordering around `VS_PROBE`/`VS_COMMIT` and clean `altSetting = 0` reset on close/unplug.
- **Dual-licensed `MIT OR Apache-2.0`** (clean-room Kotlin implementation; zero LGPL).

## License
Dual-licensed under [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE), at your option.
