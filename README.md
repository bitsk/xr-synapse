# xr-synapse

Five-realm heterogeneous spatial fusion daemon for openKylin XR 1.0 (Project Lumen / 灵犀 · Synapse).

## Five Execution Realms

1. **Local Virtual Android (Waydroid multi-window)**: zero-encode per-window `DMA-BUF` into `xr-wayland`, auto-frozen when idle.
2. **Physical Mobile (iOS BLE ANCS/AMS/HFP + Android LAN/USB companion)**: `<30 ms` hardware-decoded `NV12 DMA-BUF`, local OTP extraction for A2XRUI autofill, and phone-as-spatial-trackpad mode.
3. **Cloud Virtual Android**: hardware-decoded `NV12 DMA-BUF` elastic offload for memory-constrained devices.
4. **LAN / Remote Windows**: Sunshine/Moonlight + FreeRDP 3.x (`RAIL` single-app seamless windows, YUV 4:4:4 text fidelity).
5. **LAN / Remote macOS**: hardware-decoded `DMA-BUF` + automatic modifier mapping (`Ctrl/Super <-> Command`) + `libei` edge fly-in pointer/keyboard sharing.

Controlled by `@openkylin-xr/dsh-plugin-synapse`; full specification in `../openkylin-xr-1.0-lumen/docs/cross-device-fusion-bus.md`.
