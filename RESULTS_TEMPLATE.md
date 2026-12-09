# SmartHear PoC - Phase 3 Results

Phone: HONOR VKP-NX9, Android 17 (API 37)   Earbuds: HONOR CHOICE Earbuds Clip (SBC/AAC)
App version (from status panel): ______   Date: ______   Earbud firmware / Game Mode default: ______

## 0. Self-test on phone
DSP self-test result (e.g. 8/8 passed): ______

## A. Latency matrix (loop-back, 2 x 20 chirps per row; ms)
| Row | Settings | Valid/total | min | median | p95 | max | stdev | queue avg | backlog avg | platform delay | underruns | re-primes | warm-up | glitches heard |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| R0 | Legacy / MIC / 1x | | | | | | | | | | | | | |
| R1 | Regulated 80 | | | | | | | | | | | | | |
| R2 | Regulated 50 | | | | | | | | | | | | | |
| R3 | Regulated 30 | | | | | | | | | | | | | |
| R4 | best + VOICE_PERFORMANCE | | | | | | | | | | | | | |
| R5 | best + UNPROCESSED (4x) | | | | | | | | | | | | | |
| R6 | best + chunk 2x | | | | | | | | | | | | | |
| R7 | best + perf hint | | | | | | | | | | | | | |
| R8 | best + Game Mode | | | | | | | | | | | | | |

Best setting chosen: ______   Why: ______
Input route / output route verified in every row? ______
Recording config line (source Android used, silenced-by-OS): ______

## B. Stability (best settings)
| Test | Underruns | Re-primes | Resyncs | Spikes >1 ms | Audible problems |
|---|---|---|---|---|---|
| 10 min screen on | | | | | |
| 30 min pocket (battery start/end %) | | | | | |
| Loud clap / loud speech | | | | | |
| Gain 4x / 8x quiet room | | | | | |

## C. Speech clarity (1-5)
| Condition | EQ off clarity / naturalness | EQ on clarity / naturalness | Notes (hiss, boomy, harsh) |
|---|---|---|---|
| Quiet, normal speech | | | |
| Soft speech 2 m, gain ____ | | | |
| Fan/TV/kitchen noise | | | |
Clearest input source: ______

## D. Robustness
| Test | Result | Notes |
|---|---|---|
| Screen off 2 / 10 min | | |
| Home / other app | | |
| Swipe from Recents | | |
| Notification Stop | | |
| Force stop (no auto-restart) | | |
| Earbuds into case: stop time, speaker silent? | | |
| Earbuds out: auto-resume time | | |
| Bluetooth off/on | | |
| Incoming call (ring / answer / end) | | |
| Music app / recorder / alarm | | |
| Permission revoke | | |
| Latency re-measure after reconnect | | |

## Anything surprising
