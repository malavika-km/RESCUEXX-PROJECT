# RESQUE-X Accelerometer & Edge AI Emergency Detection Architecture

## 1. Repository & Stack Analysis
- **Mobile Framework:** Native Android (Kotlin `2.2.10`, Android Gradle Plugin `9.4.1`, Gradle `9.6.0`, `minSdk = 24`, `targetSdk = 35`, `compileSdk = 35`).
- **UI Toolkit:** Jetpack Compose (Material 3, `composeBom = 2026.02.01`) with `DarkBlue (#102A43)`, `EmergencyRed (#D62828)`, `BackgroundColor (#F3F6FA)`, and `CardBlue (#E4EEFA)`.
- **Local Storage:** Room (`2.8.4` with KSP) in `EmergencyDatabase` (`resque_x_database`), upgraded non-destructively from `version = 1` (`EmergencyEntity`) to `version = 2` (`EmergencyEntity` + `EmergencyEventEntity` via `MIGRATION_1_2`).
- **Existing Edge AI & Signal Processing:**
  - `LlamaCppOfflineQwenEngine` + `ModelManager` (`qwen2.5-0.5b-instruct-q4_k_m.gguf`) + `FirstAidRetriever` + `EmergencyNlpProcessor` (text/multimodal first-aid RAG & SLM — unsuitable for sub-second 50 Hz inertial classification).
  - `PulseSignalProcessor` + `CameraPulseDetector` (Camera2 PPG sliding-window signal processing).
- **Location & SOS Integration:**
  - `LocationHelper` (`LocationManager` GPS & Network providers).
  - `EmergencyRouter` & `ChatScreen` (`112` / `911` `ACTION_DIAL` SOS).
- **Backend Gateway:** Node.js + Express (`backend/server.js`, port `8000`).

---

## 2. Accelerometer Data-Flow Diagram

```
[Android SensorManager]
  ├── TYPE_ACCELEROMETER (Adaptive: 12.5 Hz batched -> 50 Hz burst on >1.55g / <0.65g)
  ├── TYPE_GYROSCOPE (Optional, active during bursts)
  ├── TYPE_GRAVITY / TYPE_LINEAR_ACCELERATION (Optional hardware sensors)
  └── LocationHelper (GPS speed & coordinates, polled <= every 5s or on impact)
          │
          ▼
[SensorPreprocessor]
  ├── Rejects NaN/Inf, out-of-order timestamps, impossible spikes (>30g)
  ├── Gravity separation (Hardware TYPE_GRAVITY or adaptive LPF alpha=tau/(tau+dt))
  ├── Linear acceleration (Hardware TYPE_LINEAR_ACCELERATION or raw - gravity)
  ├── Magnitude = sqrt(X^2 + Y^2 + Z^2), 1g = 9.81 m/s^2
  ├── 3-tap median + EMA noise smoothing
  └── Bounded ArrayDeque rolling buffers (400 accel samples, 200 gyro samples)
          │
          ▼
[MotionFeatureExtractor] (Pure Kotlin sliding window, ~4.5s)
  ├── Mean, Max, Min, StdDev, Variance, RMS, Peak G-Force, SMA, Max Jerk
  ├── Free-fall duration (<0.62g), Impact duration (>1.85g)
  ├── Pre/Post Orientation Change (deg), Post-impact inactivity (ms) & tail StdDev
  ├── Periodic Gait/Cadence Score (1.05-4.0 Hz peak regularity)
  ├── Bounce cluster count & Shake directional reversal count
          │
          ▼
[SensorFusionEngine + RuleBasedMotionClassifier (MotionClassifierEngine)]
  ├── Suppresses walking, running, stairs, table placement, speed breakers, picked-up phone drops
  ├── Multi-stage scoring: FALL | COLLISION_ACCIDENT | ABNORMAL_MOVEMENT | MANUAL_SHAKE_SOS
  └── Emits MotionClassificationResult (Severity + Confidence + Rationale)
```

---

## 3. Emergency Detection Workflow Diagram

```
MotionClassificationResult (POTENTIALLY_CRITICAL) + Cooldown Clear (45s)
          │
          ▼
[EmergencyDetectionCoordinator]
  ├── Persists initial EmergencyEventEntity (CONFIRM_PENDING, ALERT_GENERATED)
  ├── Captures available GPS fix (LocationHelper)
  ├── Triggers haptic/alarm cue & displays EmergencyConfirmationOverlay (15-30s)
          │
    ┌─────┴──────────────────────┬──────────────────────────┐
    ▼                            ▼                          ▼
[User Confirms]        [Countdown Expires]        [User Cancels ("I'm OK")]
(CONFIRM_USER)         (CONFIRM_AUTO_TIMEOUT)     (CONFIRM_CANCELLED)
    │                            │                          │
    └─────────────┬──────────────┘                          ▼
                  ▼                               Log local false alarm + 45s cooldown
       [EmergencySosDispatcher]
         ├── Optional direct SMS via SmsManager (if contact set + SEND_SMS granted)
         │     -> Tracks carrier SENT PendingIntent (TRANSMITTED vs FAILED)
         ├── Online? POST /api/v1/emergency-events (idempotent by eventId)
         │     ├── HTTP 2xx -> SOS_DELIVERED + SYNC_SYNCED
         │     └── Offline/Error -> SOS_QUEUED_OFFLINE + SYNC_PENDING / SYNC_FAILED
         └── NetworkConnectivityMonitor auto-syncs pending events when online returns
```

---

## 4. Battery & Performance Optimization
1. **Adaptive Sampling:** Idles at ~12.5 Hz (`samplingPeriodUs = 80_000`) with hardware FIFO batching (`maxReportLatencyUs = 400_000`) when supported, avoiding continuous CPU wakeups. Escalates to 50 Hz (`20_000 µs`) only for ~6.5s when magnitude crosses `> 1.55g` or `< 0.65g` (or while Developer Diagnostics is open).
2. **Auxiliary Sensor Gating:** Gyroscope, Gravity, and Linear Acceleration listeners are only registered during active motion bursts or diagnostics, not during idle monitoring.
3. **Bounded Zero-Leak Buffers:** Fixed-capacity `ArrayDeque` buffers (400 accel, 200 gyro) prevent heap growth; continuous raw sensor streams are never written to Room DB.
4. **Throttled UI & GPS:** UI StateFlow telemetry updates are throttled (~12 Hz); GPS snapshots are cached for >= 5 seconds and refreshed on impact.
5. **Lifecycle Cleanup:** `unregisterListener` and `HandlerThread.quitSafely()` execute deterministically on stop.

---

## 5. Offline & Online Hybrid Behavior
- **Offline:** Accelerometer capture, gravity/linear separation, feature extraction, Rule-Based Edge classification, Room DB persistence, confirmation countdown, GPS coordinate lookup, optional `SmsManager` SMS dispatch, and `ACTION_DIAL` (`tel:112`) all operate with **zero internet dependency**.
- **Online:** `NetworkConnectivityMonitor` detects validated internet restoration and triggers `EmergencySosDispatcher.syncPendingEvents()` to `POST /api/v1/emergency-events` with `eventId` deduplication and bounded retries (`MAX_RETRY_ATTEMPTS = 5`).
- **Delivery Transparency:** Statuses strictly separate `ALERT_GENERATED`, `QUEUED_OFFLINE`, `TRANSMITTED` (sent to carrier/socket), and `DELIVERED` (confirmed only after HTTP 2xx acknowledgement from backend).

---

## 6. Known Limitations & Safety Disclaimers
1. **Phone Drop vs. Human Fall:** Physically, a phone dropped onto a hard floor can exhibit free-fall, impact > 2.5g, orientation shift, and stillness if left on the ground. Mitigation uses elastic bounce-cluster penalization and post-impact stillness verification (picking the phone up cancels/downgrades the event), plus the 15–30s user confirmation countdown. However, a phone dropped and left untouched can still trigger a confirmation prompt.
2. **Background OS Restrictions:** Android 12–15 OEM battery savers (Doze, App Standby, vendor task killers) and missing `POST_NOTIFICATIONS` / battery optimization exemptions can throttle or terminate `MotionMonitoringService`. The app reports actual service/battery status honestly and never bypasses OS restrictions.
3. **Model Validation:** Because no labeled physical-device dataset and trained TFLite weights exist in this repository, `RuleBasedMotionClassifier` provides a deterministic, calibrated baseline behind the `MotionClassifierEngine` interface. Synthetic unit tests do not substitute for real-world clinical or crash-test validation.
4. **Medical Disclaimer:** RESQUE-X never diagnoses medical conditions and never guarantees emergency detection or rescue. Manual `SOS 112` remains accessible at all times.

---

## 7. Physical-Device Testing Instructions (Safe Protocol)
> **Safety Rule:** Never perform real falls, vehicle crashes, or dangerous impacts during testing. Use padded surfaces for phone-drop tests and synthetic simulator triggers for high-G collision tests.

1. **Setup & Launch:**
   - Start backend (optional for online sync): `cd backend && npm start` (port `8000`; use `adb reverse tcp:8000 tcp:8000` for USB physical devices or `http://10.0.2.2:8000` on emulator).
   - Build & install debug APK onto Android device (`minSdk 24+`).
2. **Sensor & Diagnostics Verification:**
   - Open **Auto Motion Detection -> Diagnostics** tab, grant consent, verify live X/Y/Z, magnitude (~9.81 m/s² stationary), sampling rate, and waveform graph.
3. **False-Positive Suite (Expect NO Critical Escalation):**
   - Walk normally for 30s, jog/run for 20s, climb 2 flights of stairs, place phone firmly on a desk, carry in a moving backpack, and drive/ride over normal speed bumps.
   - Perform a **padded phone drop** onto a thick mattress/pillow (~1m) and pick the phone up within 1–2s -> verify it does not auto-escalate.
4. **Countdown, Cancellation, Offline & Sync Verification:**
   - Use **Diagnostics -> Simulate Fall / Simulate Impact** (or gentle mattress drop left untouched if testing sensor trigger) to verify the 15–30s countdown overlay, alarm/vibration, **Cancel False Alarm** logging, **Confirm Emergency** `tel:112` handoff, and **Airplane Mode** offline queue -> reconnect Wi-Fi -> verify **History** transitions from `PENDING_SYNC` / `QUEUED_OFFLINE` to `SYNCED` / `DELIVERED`.
5. **Background & Screen-Off Check:**
   - Enable **Background Monitoring Service**, turn screen off for 5 minutes, verify persistent notification and whether OEM battery optimization pauses sensor delivery.
