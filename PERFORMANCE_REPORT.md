# SmartHear PoC - Phase 3 Performance Report (before / after)

Reference setup: **HONOR VKP-NX9, Android 17 (API 37)**, **HONOR CHOICE Earbuds Clip**, built-in mic -> Bluetooth A2DP, 48 kHz mono PCM16.

> **Rule for this document:** a number appears in the *After* column only after you measured it on the phone.
> Everything marked **hypothesis** is reasoning, not a measurement. Nothing here claims an improvement yet.

## 1. Before (Phase 2, measured by you on the phone)

| Metric | Phase 2 result |
|---|---|
| Routing | input VERIFIED built-in mic, output VERIFIED Bluetooth A2DP |
| Audio quality | clear, understandable, "a little noticeable delay" |
| AudioTrack underruns / read errors | 0 / 0 |
| App-side latency estimate | 128 ms (capture chunk + AudioTrack queue only) |
| Loop-back min / median / max | 260 / 881 / 1501 ms (inconsistent) |
| "Scheduling gaps" | 820 |
| Input peak | 1 % |

## 2. What the Phase 2 data most likely means (hypotheses to be confirmed)

**H1 - the 128 ms is mostly a standing queue created at start-up, not a fixed cost.**
Capture runs in real time; at start the Bluetooth sink needs a while before it begins consuming audio. During that stall the loop keeps writing, so the AudioTrack queue fills. Once the sink starts, production equals consumption, so the queue never drains again and stays at roughly the start-up delay for the whole session (0 underruns is consistent with this). If true, it is pure latency with no benefit and can be removed by flow-controlling the start-up (Phase 3 "regulated queue"). *Check:* Phase 3 reports queue depth (now/avg/max) separately.

**H2 - the loop-back numbers were unreliable because the detector was a plain amplitude threshold.**
It fired on any sound louder than the threshold. With an open-ear clip earbud, weak coupling to the mic and an input peak of only 1 %, the real click was probably below threshold much of the time, so the detector latched onto ambient noise at random times (hence 881 median, 1501 max). The 260 ms minimum may be a real detection but cannot be trusted. Phase 3 replaces it (section 4).

**H3 - the "820 scheduling gaps" counter was ill-defined.**
It counted every loop iteration longer than 4 chunks. The loop also blocks inside `AudioTrack.write` whenever the queue is full, and Bluetooth sinks consume in bursts, so most of those "gaps" were probably legitimate waiting, not the audio thread being descheduled. Phase 3 reports read-wait, write-block, processing time and "non-blocking work > 1 ms" separately so the cause can be seen.

**Context (from HONOR's product pages, not measured):** the Earbuds Clip uses Bluetooth 5.3 with **SBC and AAC only** (no LE Audio codec listed) and has a **Game Mode** in the HONOR AI Space app that HONOR says reduces latency by up to 37 % but "is prone to interference lags". Classic A2DP with AAC/SBC generally adds on the order of 100+ ms by itself; the exact figure for these earbuds is what the loop-back "remainder" line will show. Part of the delay is therefore outside the app's control.

## 3. What changed in Phase 3

| Area | Change | Default |
|---|---|---|
| Output queue | **Regulated queue**: during start-up the app discards stale capture and keeps the queue full of silence until the sink is really consuming, then holds a constant target depth (30/50/80/120 ms selectable). Re-primes only when the queue is nearly empty; auto-raises the target by 5 ms after an underrun. `setBufferSizeInFrames` caps the effective buffer. | Off (legacy Phase 2 behaviour) |
| Input backlog | Measures the platform capture backlog (`AudioRecord.getTimestamp`) and discards stale capture if more than 40 ms stands. | With regulated mode |
| Input source | Selectable: MIC / **VOICE_PERFORMANCE** (documented for live monitoring) / UNPROCESSED / VOICE_RECOGNITION. The source Android actually used and whether it silenced us are shown. | MIC |
| Chunk size | 1x / 2x / 4x native burst. | 1x |
| Scheduling | Optional ADPF performance-hint session; priority `URGENT_AUDIO` as before. All buffers pre-allocated; no allocation in the loop. | Off |
| DSP | float chain: smooth gain ramp, optional Clarity EQ, **peak limiter** (replaces hard clip). Gain up to 8x (live). | Gain 1x, EQ off |
| Latency test | **Chirp + normalised matched-filter** detection, N trials (10/20/50), counted in capture samples (immune to timer/burst jitter), rejects weak/absent detections, reports min/median/mean/p95/max/stdev and a breakdown. | 20 trials |
| Statistics | Queue, backlog, platform-reported delay, read/write/DSP timing, late periods, re-primes, resyncs, warm-up time. | always |
| Packaging | Fixed debug keystore so updates install over the previous build. | - |

Not changed: routing logic, device verification, speaker-safety teardown, focus handling, foreground service, permissions (still only RECORD_AUDIO, FOREGROUND_SERVICE(_MICROPHONE), POST_NOTIFICATIONS).

## 4. How the latency is now measured

Phase 2 timed `write` -> "peak seen" with a wall clock. That mixes in read/write bursts and wake-up jitter.
Phase 3: a 40 ms chirp (1.5-7.5 kHz) is written to the output; the capture stream is saved from that chunk onward; a worker thread finds the chirp by normalised cross-correlation; **latency = lag in samples / sample rate**. A detection is accepted only if its peak is >= 8x the correlation noise floor (pure noise peaks at about 5x in my tests).

* It measures: our output queue + Bluetooth + earbud + air gap + microphone path + our capture buffering. A live sound crosses the same stages, so this approximates mic-to-earbud latency to within about one chunk.
* **Breakdown printed with the result:** chunk, input backlog and output queue (what the app controls) vs. **remainder = median - app part** (Bluetooth codec/radio/earbud, audio HAL, mic hardware, anything unmeasured). The remainder is *derived*, not directly measured.
* **Uncertainty:** about +/- one chunk (4-10 ms) systematic from chunk alignment; +/-1 ms from sampling/acoustics; trial-to-trial spread is the reported stdev. Poor earbud-to-mic coupling causes rejected trials, not wrong numbers.
* "Platform-reported output delay" (AudioTrack timestamp) is shown for comparison only; vendors implement it inconsistently for Bluetooth.

## 5. Algorithm validation (run on a PC, NOT on the phone)

`SelfTest.kt` ran on OpenJDK 21 / Linux x86-64 with synthetic signals: **8 / 8 passed**:
FFT round trip (error 3e-13); chirp found at the exact sample in 30 synthetic captures at +12 / 0 / -6 dB per-sample SNR; 0 false detections in 40 noise-only captures (highest noise PNR 5.1 vs. threshold 8); correct detection despite a loud 100 ms noise burst; limiter holds a x4 overdrive to 0.890 and leaves a quiet signal untouched; Clarity EQ measured response equals the analytic design to 0.00 dB (-4.9 dB @100 Hz, +4.0 dB @2.8 kHz, +1.9 dB @5 kHz); EQ stable on 5 s of white noise; percentile helper correct.
This proves the **math**, not the Bluetooth path. The same self-test runs on the phone with the **DSP self-test** button; its result is still to be collected.
The Kotlin sources also compile against the Android API 34 library; no Gradle/CI build or device run has happened yet.

## 6. After (to be measured on the HONOR VKP-NX9) - fill in from the shared reports

Settings recipe per row is in `TEST_CHECKLIST.md`. 20 chirps x 2 repeats per row. Chirp numbers in ms.

| # | Setting | Valid trials | min | median | p95 | max | stdev | queue avg | backlog avg | underruns | re-primes | glitches heard |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| R0 | Legacy, MIC, 1x (Phase 2 reproduction with the new measurement) | | | | | | | | | | | |
| R1 | Regulated 80 ms | | | | | | | | | | | |
| R2 | Regulated 50 ms | | | | | | | | | | | |
| R3 | Regulated 30 ms | | | | | | | | | | | |
| R4 | best of R1-R3 + VOICE_PERFORMANCE | | | | | | | | | | | |
| R5 | best + UNPROCESSED (gain 4x) | | | | | | | | | | | |
| R6 | best + chunk 2x | | | | | | | | | | | |
| R7 | best + performance hint | | | | | | | | | | | |
| R8 | best + earbuds Game Mode on | | | | | | | | | | | |

**What counts as an improvement:** median loop-back at least 15 ms lower than R0, p95 not worse, >= 20 valid trials in each of two repeats, **and** 0 underruns, 0-2 re-primes and no audible glitch in a 10-minute run. A lower number that comes with dropouts is a regression, not a gain.

## 7. Oboe / AAudio evaluation (reasoned, not measured)

Not adopted in this phase, deliberately: adding C++/NDK would be a large change with no evidence yet that it helps.
* For the **Bluetooth output**, my understanding is that the lowest-latency AAudio path (MMAP) is not used for A2DP, so output latency would go through essentially the same platform path as `AudioTrack`; the Bluetooth codec delay is outside both APIs. *Unverified on this phone.*
* Oboe/AAudio could help on the **input side** (lower capture latency) and with **callback-thread scheduling**.
* **Decision rule:** consider an Oboe prototype only if the Phase 3 data shows a large input-side share (chunk + backlog + the remainder not explained by Bluetooth) or persistent "non-blocking work > 1 ms" spikes that ADPF/chunk-size do not fix. If the loop-back remainder is dominated by Bluetooth, an Oboe rewrite would not meaningfully reduce latency.

## 8. Speech clarity investigation

| Option | Status | Notes |
|---|---|---|
| Gain with smooth ramp + peak limiter | Implemented | Replaces hard clipping; limiter is NOT a hearing-safety guarantee. |
| **Clarity EQ** (120 Hz low cut + 4 dB at 2.8 kHz) | Implemented as an experiment, off by default | Simple spectral shaping, deterministic response (verified analytically), negligible CPU. Not noise suppression, not hearing-loss correction. Evaluate by live A/B in the app. |
| Bass / Mid / Treble sliders | Deferred | Straightforward with the same biquad code once latency is settled. |
| Noise suppression (RNNoise, WebRTC NS) | Deferred | Any frame-based suppressor adds at least its frame length (about 10 ms) plus CPU, and can make voices sound processed. Add only after the latency baseline is settled and only if it can be shown not to hurt naturalness. |
| Platform NoiseSuppressor / AEC / AGC | Availability is printed in the report, not used | Behaviour and latency are vendor-specific and designed for voice calls. |

## 9. Known unknowns after Phase 3 (all need your phone)

* Whether `setBufferSizeInFrames` on a Bluetooth `AudioTrack` actually limits the queue on this phone (the report shows the *effective* size and measured queue).
* Whether the Bluetooth sink starts consuming during warm-up (warm-up time and a "TIMED OUT" flag are reported).
* Whether `VOICE_PERFORMANCE` / `UNPROCESSED` give the built-in mic route, a lower input delay, or different loudness.
* Whether the ADPF hint changes scheduling on Android 17 on this device.
* Whether Game Mode on the earbuds lowers the remainder.
* Behaviour with screen off, calls and Bluetooth drops with the new buffering (the regulated path has not run on any phone yet).
