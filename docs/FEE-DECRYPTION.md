# FEE (FRC-0120) decryption — implementation guidance

Status: **guidance only**. No songbook code changes yet. Decision needed
before wiring: dual-read vs. hard cutover (see below).

## Why this exists

- Haven's only ciphertext format is **FEE (FRC-0120)**, implemented in
  `haven-cli` (`haven_cli/crypto/fee.py`): COSE_Encrypt (tag 96) /
  COSE_Encrypt0 (tag 16) envelope + AES-256-GCM STREAM chunks (Scheme 2,
  alg `-65793`) or single-shot (Scheme 1, alg `3`), with A256KW (`-5`)
  and/or ECDH-ES+A256KW over X25519 (`-31`) recipients.
- `core-crypto`'s `HavenCipher` uses a **different custom wire format**
  (`base IV 12 || index u32 LE || len u32 LE || chunk`, chunk IV = base
  IV XOR big-endian counter in bytes `4..12`) and the **legacy** bare
  `IV || ciphertext` shape. It cannot decrypt FEE blobs.
- New Maven module **`io.github.haven-hvn:ic-crypto-fee`** (in the
  `ic-kotlin` repo, already wired into the umbrella `io.github.haven-hvn:ic-kotlin`
  and the BOM) mirrors `fee.py` decryption: full, chunk-range
  (`O(chunk_size)`), Scheme 1 + 2, both recipient types, strict
  FRC-0120 CBOR validation. Tested against the same go/TS fixtures as
  haven-cli. Zero new dependencies (JCE AES-GCM + pure-Kotlin X25519).

## Recommendation: dual-read, don't replace yet

`HavenCipher` stays the fallback for legacy payloads. New path activates
only when the input is a FEE blob:

1. **Detect**: `Fee.isFeeBlob(prefix)` on the first bytes of the piece
   (after CAR stripping — see below).
2. **FEE path**: `Fee.decryptBytesWithKek` / `decryptRangeWithKek` /
   `decryptBlobWithCek`. KEK still comes from the existing VetKD unwrap
   in `core-haven-aol` (`IbeCiphertext.decrypt` → 32-byte KEK): unchanged.
3. **Legacy path**: existing `HavenCipher.decrypt` / `decryptStream`.

Swap the fallback off only after a corpus check shows zero legacy-format
pieces in the wild (gate mode / piece metadata, cache contents).

## Where it plugs in

- `core-crypto` (`DecryptOnStore.kt`, `CarContainer.kt`, `HavenCipher.kt`):
  add the FEE branch next to `HavenCipher`, do not delete it in the same
  change. `stripCarContainer` is unchanged — FOC `/piece` serves CARv1,
  and `ic-crypto-fee` does **not** strip CAR; it decrypts the raw FEE
  blob (`envelope || ciphertext`).
- `core-haven-aol` (`HavenAolImpl.kt`): no change. It already yields the
  KEK; `ic-crypto-fee` unwraps the per-file CEK from the envelope.
- `core-player` (`MediaStager.kt`): streaming playback currently uses
  `HavenCipher.decryptStream` over a `Flow`. `ic-crypto-fee` is
  buffer/file/range oriented (`BytesFeeRangeSource`, `FileFeeRangeSource`) —
  for playback, stage via `FileFeeRangeSource` on the staged file (or a
  spool file) and `decryptRangeWithKek` per seek; do not buffer whole
  videos in memory.

## Dependency

- `core-haven-aol/build.gradle.kts` already consumes
  `io.github.haven-hvn:ic-kotlin:0.1.0` / `ic-agent:0.1.0`. After the new
  version lands on Maven Central, bump **both** coordinates together (the
  umbrella re-exports `ic-crypto-fee`, so no new pin is needed at app
  level). Until the release is published, this guidance is not actionable
  in code.
- The new module publishes as `io.github.haven-hvn:ic-crypto-fee` with the
  same group/version/publish setup as the other `ic-kotlin` modules.

## API cheat sheet

```kotlin
// Full decrypt with an already-unwrapped KEK (VetKD IBE output).
val plaintext = Fee.decryptBytesWithKek(blob, kek)

// Range decrypt (Scheme 2: only envelope + affected chunks are read).
val slice = Fee.decryptRangeWithKek(BytesFeeRangeSource(blob), 100, 5000, kek)
val fileSlice = Fee.decryptRangeWithKek(FileFeeRangeSource(stagedFile), 100, 5000, kek)

// CEK-known paths (tests, interop vectors).
val plaintext = Fee.decryptBlobWithCek(blob, cek)
val plaintext = Fee.decryptBlobWithX25519(blob, x25519Priv, kid)

// Envelope peek (alg / chunk_size / recipients) without decrypting.
val env = Fee.parseEnvelope(blob)
```

Errors: `IllegalArgumentException` = FRC-0120 / CBOR violation (bad input);
`IllegalStateException` = unwrap failure or `FEE AES-GCM verification
failed on chunk N` (wrong key / tampered). Map both to the existing
`HavenError.PlaybackDecryptFailed` at the `core-crypto` boundary.

## Suggested acceptance tests (when adopting)

- Round-trip: encrypt in haven-cli (`encrypt_bytes_fee` / `encrypt_file_fee`
  with stubbed or real VetKD), decrypt via the new path, byte-compare.
- Fixture parity: decrypt the 6 vectors in
  `haven-cli/tests/crypto/fixtures/fee-vectors/` (already test resources in
  `ic-crypto-fee`).
- Mixed corpus: one FEE piece + one legacy piece through the same public
  entry point, both must play; truncated chunk must fail closed, never
  emit partial plaintext.
