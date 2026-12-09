# SmartHear PoC - Phase 3 Test Checklist (HONOR VKP-NX9 + HONOR CHOICE Earbuds Clip)

Goal: measure, with the new instrumentation, whether the regulated queue and other options reduce latency **without** glitches, and check clarity and robustness. Tap **Share report** after every numbered test (or screenshot the status panel) and paste into `RESULTS_TEMPLATE.md`.

General rules
- Earbud volume **low** at the start. Do not wear the earbuds during **Measure latency** (it plays loud chirps).
- Settings marked "next Start" need **Stop -> change -> Start**. Gain and Clarity EQ are live.
- After every Start wait **10 seconds** (warm-up) before measuring. The status headline must say `ACTIVE - input and output routes VERIFIED` and "Warm-up" must show a time (not TIMED OUT).
- Same room, same phone position (flat on a table, mic side facing you), same earbud for every row. Keep the room quiet during measurements.
- A result only counts if the shared report shows **>= 15 valid trials of 20**. If many are rejected: press the earbud's speaker opening firmly against the phone's microphone hole (usually the bottom edge), raise earbud volume a little, repeat.

## Step 0 - Install the update
- [ ] **Uninstall the old SmartHear PoC first** (long-press icon > App info > Uninstall). The Phase 2 APK was signed with a different random debug key; this build uses a fixed key, so the first install needs a clean slate. Later updates will install over it.
- [ ] Install the new APK (instructions in README). Header must read `App version: 0.2.0-phase3`.
- [ ] Grant microphone and notification permission.
- [ ] Tap **DSP self-test**. Expected: `8/8 passed`. Share the log text (proves the math runs correctly on this phone's runtime).
- [ ] Share a report with nothing running (records environment, native burst size, effects available).

## Block A - Latency matrix (the key measurements)
For each row: set the options, **Start**, wait 10 s, **Measure latency** with 20 chirps, then repeat the measurement once more without restarting (2 x 20 trials). Share the report. Output policy: Bluetooth only, gain 1x, Clarity EQ off, ADPF off unless the row says otherwise.

| Row | Input source | Chunk | Output buffering | Other |
|---|---|---|---|---|
| R0 | MIC | 1x | Legacy Phase 2 | - |
| R1 | MIC | 1x | Regulated 80 ms | - |
| R2 | MIC | 1x | Regulated 50 ms | - |
| R3 | MIC | 1x | Regulated 30 ms | - |

Pick the best of R1-R3 = lowest median with **0 underruns and 0-2 re-primes in the following 3 minutes of normal listening**. Then change **one thing at a time** from that best row:

| Row | Change from best |
|---|---|
| R4 | Input source VOICE_PERFORMANCE |
| R5 | Input source UNPROCESSED (set gain 4x: it is much quieter) |
| R6 | Chunk 2x |
| R7 | Performance hint checked |
| R8 | In the **HONOR AI Space** app turn on the earbuds' **Game Mode** (it switches off when Bluetooth disconnects) |

- [ ] R0-R3 done and reported.
- [ ] R4-R8 done and reported.
- [ ] Note for each row: median, p95, max, underruns, re-primes, queue avg, backlog avg, platform-reported delay, warm-up time, and whether you heard any click/dropout.
- [ ] In R0 compare the new report's **queue avg** to the Phase 2 estimate (128 ms). This confirms or refutes the "standing queue" hypothesis.

## Block B - Stability with the best settings
- [ ] 10 minutes continuous, screen on: underruns, re-primes, resyncs, "non-blocking work > 1 ms", late periods; any audible dropout/click/distortion?
- [ ] 30 minutes continuous, phone in pocket, battery % before and after.
- [ ] Clap close to the phone and speak loudly close to the mic: any distortion beyond the limiter's smooth level reduction?
- [ ] Gain 4x and 8x in a quiet room: hiss level, feedback if the earbud is brought near the mic.

## Block C - Speech clarity (subjective, controlled)
Setup: phone on a table, a person (or yourself reading aloud) speaking normally 1 m away, best latency settings. Use the **live** Clarity EQ checkbox to A/B without restarting. Rate 1-5 each time (5 = best). Repeat for each condition.
- [ ] Quiet room, normal speech: clarity ____ naturalness ____ (EQ off) / clarity ____ naturalness ____ (EQ on)
- [ ] Soft speech (whisper-level, 2 m): same ratings, gain 2x then 4x.
- [ ] Background noise (fan, TV, kitchen) with speech: same ratings; is hiss or noise worse with EQ on?
- [ ] Which input source sounded clearest (MIC / VOICE_PERFORMANCE / UNPROCESSED)? Any difference in loudness?
- [ ] Any "boomy" or harsh character? Does the limiter ever audibly pump?
Do not conclude anything about "medical" benefit; this is only about perceived clarity and naturalness.

## Block D - Robustness (best settings; verify with the report and your ears)
- [ ] **Screen off:** 2 min, then 10 min. Audio continues? input level still moving (no "digital silence" warning)? Report `silenced-by-OS`.
- [ ] **Home / other app:** audio continues while using another app?
- [ ] **Recent-apps removal:** swipe the app away: audio and notification continue? Check at 1 and 5 min.
- [ ] **Notification Stop:** stops audio, notification disappears, app shows IDLE.
- [ ] **Force stop** (Settings > Apps > SmartHear PoC > Force stop): everything stops and does **not** restart by itself within 2 min.
- [ ] **Earbuds into case** while running: stops within about 1 s, **no sound from the phone speaker**, state WAITING_FOR_DEVICE. Take them out: auto-resume within seconds; warm-up runs again; routes VERIFIED again; latency test still works.
- [ ] **Bluetooth off/on** from quick settings: same expectations.
- [ ] **Incoming call:** ringing / answered / ended: state shown, audio stops safely, resumes afterwards? Does the earbud audio go to the call?
- [ ] **Other interruptions:** music app starts, voice recorder/camera video, alarm/timer: what happens and does it recover?
- [ ] **Permission revoke** while running (Settings > Permissions > Microphone > Deny): behaviour; no auto-restart.
- [ ] After a call or reconnect, re-measure latency once (R-best settings): did the regulated queue stay at target (queue avg ~ target)?

## What to send back
1. DSP self-test result from the phone.
2. Shared reports for R0-R8 (or screenshots of the status panel with the loop-back section).
3. `RESULTS_TEMPLATE.md` filled in (short answers are fine), including clarity ratings and robustness pass/fail.
4. Anything surprising: clicks at queue re-prime, long warm-up, TIMED OUT warm-up, route mismatch, silence warning.
