# xr-synapse

Synapse is the Lumen local fusion broker. A session may bind one enrolled adapter for each of Waydroid, a physical phone, cloud Android, Windows and macOS. A missing adapter appears as unavailable. The Rust process opens Unix sockets only.

## Session startup

`xr-synapse-session -- xr-shell-direct ...` starts the daemon and compositor with opposite ends of a private connected Unix seqpacket pair. It owns the private runtime directory, terminates both children when either exits, and cleans the control socket. The WM consumes the inherited descriptor on startup. A system-level desktop supervisor uses `--handoff-fd` to receive only the WM endpoint via SCM_RIGHTS while the wrapper and adapters retain the ordinary user identity. Closing that supervisor channel withdraws the broker lifetime. The public control path defaults to `$XDG_RUNTIME_DIR/xr-synapse/control.sock`.

A supervisor with an existing adapter passes `--adapter REALM=FD` to the session wrapper. A pre-enrolled desktop client or local Waydroid service can also be scheduled through systemd with `--unit REALM UNIT PEER_DIGEST`. The unit adapter observes the actual user service and acknowledges start, thaw, or freeze after reading its state. Waydroid uses `local` for the third argument. Its adapter queries the actual container state and session owner with `GetSession`; it uses `Freeze` and `Unfreeze` on the upstream D-Bus interface. A configured user unit supplies cold startup. [Waydroid container manager](https://github.com/waydroid/waydroid/blob/main/tools/actions/container_manager.py) Only a Waydroid adapter that negotiates both scheduling and window lease reporting can trigger automatic idle freeze.

## Wire protocol

Each Unix SOCK_SEQPACKET datagram carries one bounded JSON object. Message types and accepted fields are defined in [the contract](src/contract.rs). The listener requires a private session directory and verifies peer credentials. Capabilities are negotiated independently on each connection. Runtime adapter descriptors and the physical gate descriptor are handed to the daemon by its supervising session.

| Channel | Requests and results |
| --- | --- |
| Agent control | `hello` negotiates version 1 and the `status`, `schedule`, or `request_gate` capabilities. Status returns five realm states, anonymous session-scoped action handles and counts. A successful schedule is dispatched until the adapter acknowledges the matching request. |
| Enrolled realm | `ready` binds the expected realm, signed-off peer fingerprint, observed state and typed capabilities. `state`, `observed` and `failed` report provider outcomes. A Waydroid producer sends `window` with one SCM_RIGHTS DMA-BUF per mapped surface. Replacement, close and disconnect drop the owned descriptor. Presentation and explicit fences remain with the Wayland producer. An active, empty realm requests freeze after 30 seconds; a mapped window requests thaw. |
| Protected offers | The adapter publishes an immutable action, short printable display labels, object digest and destination peer fingerprint. Pairing, file export, microphone and sensitive clipboard requests reach the same protected panel. Every request binds the agent connection, realm, complete offer and fresh nonce. The adapter may withdraw before approval. A controller release on the WM-owned panel decides the matching digest on the private channel. Each approved offer dispatches at most once. Cancellation, requester disconnect and expiry discard the intent. Adapters must execute the exact immutable object and peer named in the approval. |
| Phone-local data | An enrolled phone sends a bounded summary to the opted-in local window adapter. The public status exposes a count. A focused local OTP field requests a one-use challenge, which is delivered to the paired phone. The matching digits return only to that local adapter within 20 seconds. A focus change sends `blur_otp` or opens a new field. The receiving app must recheck its focused field before insertion. |

The repository supplies the bus, session wrapper and enrolled systemd service scheduler. Device-specific BLE/USB transports, remote display codecs and the Waydroid producer that supplies actual surface leases belong to the corresponding adapter integrations.

## Acceptance

Run `tests/check_bus.py PATH_TO_XR_SYNAPSE --wm-fixture PATH_TO_COGNITIVE_FIXTURE` after building the locked release. The test negotiates five controlled adapter endpoints, checks four protected operations on both the broker transport and the HyperSpace host controller fixture, rejects reuse, and checks local OTP and state acknowledgement. Add `--idle-freeze` to wait for the full idle interval. `tests/check_unit.py PATH_TO_XR_SYNAPSE` uses the current systemd user manager and one uniquely named transient service to exercise actual cgroup freeze/thaw, query its independent `FreezerState`, and clean up. Hardware-specific endpoint and presentation measurements require connected providers and a headset.
