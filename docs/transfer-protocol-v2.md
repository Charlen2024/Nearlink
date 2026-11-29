# Nearlink Transfer Protocol v2

This document defines the logical transfer contract shared by the desktop HTTP adapter and Android phone socket adapter. The wire framing differs, but transfer identity, offsets, retry behavior, size limits, and completion rules must stay equivalent.

## Shared invariants

- A transfer is identified by a sender-generated 32-character hexadecimal `transferId`.
- Shared immutable metadata for that ID is sender device ID, file name, content type, total byte length, and SHA-256. Creation time is adapter-specific presentation metadata: the phone socket adapter carries the sender's original timestamp, while the HTTP adapter records the receiver's commit time. It must not be used to identify a transfer or reject an otherwise matching resume.
- The sender's display name is presentation metadata, not transfer identity; it may change without invalidating a resumable transfer. Receivers may retain the first observed display name in history.
- Files are limited to 1 GiB; zero-byte files are valid and complete without chunks. Chunks are non-empty and at most 4 MiB.
- The receiver acknowledges the next durable byte offset only after writing and syncing a chunk.
- An exact duplicate chunk is idempotent. Reusing an offset with different bytes or changing metadata for an existing ID is rejected.
- Completion requires the exact declared length and matching SHA-256. Only then may the receiver expose the file in history.
- A lost response is resolved by querying status with the same transfer ID and metadata. The sender resumes at the receiver's confirmed offset.
- The receiver commits the verified file atomically; history insertion is idempotent by transfer ID.
- A receiver must provide a 64-character hexadecimal SHA-256 for downloadable files. Clients must reject a missing or malformed digest and must not expose the partial file.
- Retryable network and server failures use bounded exponential backoff with jitter. Before retrying a chunk after an ambiguous response, the sender queries the durable offset; it must not assume that a failed response means the bytes were not written.
- Concurrent transfers are bounded by each endpoint. Chunk offsets are serialized within one transfer; independent transfer IDs may progress concurrently.

## Logical operations

| Operation | HTTP adapter | Android phone adapter |
| --- | --- | --- |
| Start / inspect | `GET /api/upload/{id}/status` | `file-start`, then `file-status` |
| Write bytes | `PUT /api/upload/{id}/chunk?offset=N` | `file-chunk` with `offset` and `chunkSize` |
| Commit | `POST /api/upload/{id}/complete` | `file-complete` |

Desktop HTTP requests use `X-Nearlink-Transfer-Protocol: 2`. Android phone file packets carry `protocolVersion: 2`; peer discovery advertises `transferVersion: 2`. Receivers report the accepted offset in the operation response. HTTP responses include `X-Nearlink-Transfer-Protocol: 2` after negotiation.

The HTTP adapter also carries request authorization fields and a short-lived approval ticket for Android-to-Windows uploads. The phone adapter authenticates the nearby peer through the existing paired-device approval flow. These transport-specific authorization steps do not change the shared transfer state rules.

## Compatibility

- HTTP receivers accept a missing protocol header for existing clients, treating the request as the current resumable contract. An explicitly unsupported version receives HTTP 426 and `X-Nearlink-Supported-Transfer-Protocol: 2`.
- If an HTTP server ignores a `Range` request and returns the complete representation with `200 OK`, the downloader must reset the effective offset to zero and truncate/replace its partial file. It must never append a complete response to saved prefix bytes; normal total-size and SHA-256 validation still apply before commit.
- Android advertises v2 before sending to a phone. A peer without that capability receives the legacy whole-file transfer format. Legacy `file` packets remain supported by v2 receivers.
- Future incompatible changes require a new protocol version rather than silently changing v2 semantics.

## Security boundary

Protocol versioning and SHA-256 detect transfer inconsistencies; they do not encrypt traffic or prove file origin. Production LAN payloads now use TLS: Windows Kestrel serves HTTPS/WSS with a stable per-installation certificate whose private key is held in the Windows current-user CNG store; Android uses a stable Android Keystore certificate for its direct-phone TLS listener. Android pins Windows' certificate fingerprint from the QR code for phone-to-desktop traffic. Desktop peer sessions and phone-to-phone sessions also pin the certificate fingerprint saved at pairing, and legacy unpinned desktop links are refused until re-paired. Android disables cleartext networking.

The QR code and multicast discovery packet carry the full SHA-256 certificate fingerprint. Multicast discovery itself is unauthenticated and remains plaintext metadata (device ID, display name, endpoint, and certificate fingerprint); it does not carry messages, files, or pairing tokens. For phone-to-phone and Windows-to-Windows first-time discovery pairing, the fingerprint is learned from the LAN discovery packet and the user must approve the pairing request. This is trust-on-first-use and does not protect the initial pairing against an active attacker able to spoof discovery; out-of-band fingerprint/SAS confirmation and revocation UX remain follow-up security work. Existing pairings without a saved fingerprint are not silently trusted.

## Current implementation boundary

Windows and Android desktop transfers use the HTTP adapter and shared C# durable store. Android phone-to-phone transfers use the socket adapter and a durable Kotlin receiver store. Both receiver stores consume the shared docs/transfer-protocol-v2-vectors.json conformance vector, which covers acknowledged offsets, sender display-name changes across resume, exact and conflicting replays, out-of-order chunks, immutable metadata conflicts, malformed SHA-256 rejection before checkpoint creation, incomplete completion, and digest mismatch recovery. The Windows HTTP receiver and Android phone socket adapter are both exercised against the same vector, including rejection responses and the zero-offset status after digest failure. Android additionally verifies resumption across a new socket connection after the sender display name changes. Sender retry state machines and every adapter-level failure case are not yet a complete conformance suite.

The Windows sender and Android senders retry transient transfer operations up to eight times per stable route with capped exponential delay and jitter. A route-generation change resets the retry budget and interrupts backoff, including Android-to-Windows grant, status, chunk, and commit requests. Android resolves a paired desktop's recent discovery beacon before each HTTP request and resolves a phone's latest recently discovered address before each socket attempt, so a LAN address change can be picked up without changing the transfer ID. Android receiver storage locks per transfer ID, so duplicate chunks for one file remain serialized while different transfers can write and hash concurrently. This is bounded recovery per route, not background-unbounded retry: if the peer remains unavailable without further route changes, the durable journal and receiver checkpoint are retained for an explicit retry.

### Resource bounds

- Receiver resume checkpoints expire after seven days without activity. Windows and Android sweep expired checkpoints at startup and at most once per hour when a new resumable transfer starts; the sweep rechecks timestamps while holding the per-transfer lock so it cannot remove a chunk currently being written. Orphaned partial files without a manifest receive a 24-hour grace period.
- Windows outgoing uploads and downloads each use a process-wide limit of three active transfers. The upload limit covers source hashing, chunk buffers, and network activity; the download limit covers active response streams and destination hashing.
- Each Windows HTTP receiver limits active upload chunk requests to three.
- Android runs transfer work on a fixed four-thread executor with a queue of 32 tasks; excess submissions are rejected to the UI instead of creating unbounded workers. Incoming phone socket requests use a separate four-thread executor with a queue of 32.
- The limits are process-local. They cap resource use on each device while allowing independent transfer IDs to make progress concurrently.

### Verification coverage

- `windows/verification` exercises receiver recovery, concurrent chunks, resumable upload and download after simulated route changes, production HTTP sender/receiver interoperability, and paired Windows hosts exchanging files in both directions.
- Android unit tests exercise phone socket and desktop HTTP transfer state machines, durable receiver checkpoints, route changes, and the shared protocol v2 conformance vector. Physical Android-to-Windows LAN transfer has also been exercised; this is separate from the deterministic loopback verifier.
