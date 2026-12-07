# Brief Coverage Self-Audit

Filled by reading `base.tla`, `MC.tla` and the cfg files in this directory.

## Two models, two jobs

| Model | Scope | Configs | Trace check |
|---|---|---|---|
| `LockProtocol.tla` (supplied, unchanged) | One lock, protocol and lease timing, SDK reply semantics | `SmallFixed.cfg` (current code), `SmallInv.cfg` (inductive `Inv`), `Small.cfg` / `MCLockProtocol.cfg` (`HeartbeatShrink = FALSE`: pre-fix regression check, expected to violate `MutualExclusion`) | `LockTrace.tla` on `../traces/*.ndjson` (accepted when `NotDone` is reported violated) |
| `base.tla` (new) | Clients, threads, keys, `locks`, `sessionMonitors`, `notMyLocks`, background loop, close(), monitors, data; the supplied DynamoDB layer inside | `MC.cfg`, `MC_hunt_s1..s7` | `Trace.tla` on client-level logs (Phase 2.5) |

`base.tla` keeps the supplied model's request semantics (applied at most once or lost; replies
ok/err/ccf independent of what happened; read-back after ccf), so the supplied `MutualExclusion` result
is re-checked in every hunt together with the new client state.

## User priorities

| Priority question | Where it is represented | Invariants | Hunt cfg |
|---|---|---|---|
| 1. Several threads of one client: two live items, or a held lock not heartbeated | Per-client `locks`/`monReg`, split acquire tail (`AcqPut`, `AcqMonKill`, `AcqMonStart`), `HbPre` outside `sync`, background loop actor | `MutualExclusion`, `HeldIsTracked`, `MonitorAliveWhileHeld` | s1, s2 |
| 2. Skip-blocking and the notMyLocks cache | `cache`, `AcqCacheGet`, `AcqCachePut` with eviction, two keys, `CacheMax = 1`, ghost `seen` | `NoEarlySteal`, `MutualExclusion` | s3 |
| 3. close() concurrent with other calls | `CloseBegin/Iter/Shut/Join`, `shut`, `hbInt`, ghost checks at return | `CloseReleasesAll`, `CloseStopsThreads` | s4 |
| 4. Session monitor callback | `mon`, `MonCheck`, due monitors block `Tick`, `HbLeases` with a lease below `Safe` | `NoLostWithoutWarning`, `NoCallbackAfterRelease`, `MonitorAliveWhileHeld`, `NoKillOfLiveMonitor` | s5, s1 |
| 5. SDK retries of applied writes | Supplied reply semantics, `MaxErr`/`MaxCcfApplied`/`MaxLose`/`MaxRbFail`, read-backs, `HbUpd1`/`HbUpd2` split | `NoFalseLossClaim`, `HandleWithinLease`, `MutualExclusion`, `HeldIsTracked` | s6, s2 |
| Additional: data with `acquireReleasedLocksConsistently = false` | `data` in item/request/handle, `inh`/`vd` request fields | `NoStaleDataInherit`, `HandleDataMatches` | s7 |
| Additional: `getLock` view passed to release/heartbeat | Not modeled; views carry an empty RVN so both calls fail their conditions | — | CR (D-11) |

Must-cover interactions: run() copy vs caller release/re-acquire (s1, s2: `HbTop` copies, `HbIter`
heartbeats one entry per step, callers act in between); release ↔ heartbeat ↔ monitor on one item
(`sync`, `RelSync`/`HbSync`, `MonCheck`; s2, s5); acquire options vs another client's heartbeat and
release (two clients in s2–s7; reentrant/skip/consistent/data options chosen per cfg). Not all option
combinations are enabled in every cfg: `OptReentrant = {TRUE, FALSE}` is not enabled in any hunt yet;
Phase 3 can add it to s1 when state space allows (the reentrant path `AcqReGet` is in the model).

## Scenarios (brief § 2)

| Scenario | Hunt cfg | Notes |
|---|---|---|
| S1 Same-key acquisitions in one client | `MC_hunt_s1_same_key_acquisitions.cfg` | One client, two threads, monitors on, no faults (slow answers are not faults) |
| S2 Heartbeat paths on one item | `MC_hunt_s2_heartbeat_loop.cfg` | One `err`; read-back failures off |
| S3 Skip-blocking cache | `MC_hunt_s3_skip_cache.cfg` | Two keys, `CacheMax = 1`, manual heartbeats so the holder can stop |
| S4 close() | `MC_hunt_s4_close.cfg` | `MaxClose = 1`, one `err` so a release can fail |
| S5 Session monitor | `MC_hunt_s5_session_monitor.cfg` | `HbLeases = {1, 3}` with `Safe = 2`; no background thread so a lock can lapse and be stolen |
| S6 Results vs DynamoDB, field updates | `MC_hunt_s6_sdk_retries.cfg` | All fault counters at 1; `HbLeases = {2, 3}` |
| S7 Lock data | `MC_hunt_s7_lock_data.cfg` | Both consistency modes, release data, replaceData |

## Invariants (brief § 5)

| Invariant | Defined | Wired in MC | Enabled in |
|---|---|---|---|
| `TypeOK` / `MCTypeOK` | base / MC | yes | MC.cfg, all hunts |
| `MutualExclusion` | base | yes | MC.cfg, all hunts |
| `HandleWithinLease` | base | yes | MC.cfg, all hunts |
| `HandleDataMatches` | base | yes | MC.cfg, all hunts |
| `MonitorStructure`, `SyncStructure` | base | yes | MC.cfg, all hunts |
| `HeldIsTracked` | base | yes | all hunts (commented in MC.cfg) |
| `MonitorAliveWhileHeld` | base | yes | all hunts |
| `NoKillOfLiveMonitor` | base | yes | all hunts |
| `NoLostWithoutWarning` | base | yes | all hunts |
| `NoFalseLossClaim` | base | yes | all hunts |
| `NoCallbackAfterRelease` | base | yes | all hunts |
| `CloseReleasesAll` | base | yes | all hunts (only s4 can reach a close) |
| `CloseStopsThreads` | base | yes | all hunts (only s4 can reach a close) |
| `NoEarlySteal` | base | yes | all hunts |
| `NoStaleDataInherit` | base | yes | s7 only: expected to fail by design with `acquireReleasedLocksConsistently = false`, so it would stop every other hunt early |

No liveness property is proposed (brief § 5), so there is no `_live` cfg.

## Findings (brief § 6.1)

| Finding | Trigger mechanism in the model | Expected violation | Hunt cfg |
|---|---|---|---|
| MC-1 | Reply to an acquire arrives after the lease; same-client thread steals via `acqExp`; late `AcqPut`/`AcqMonKill` | `HeldIsTracked`, `NoKillOfLiveMonitor` | s1 (MaxTime 7 ≥ two leases + steps) |
| MC-2 | Background `HbSync` in flight at lease end; caller `HbBegin` → `HbPre` sees expired | `HeldIsTracked` | s1, s2 |
| MC-3 | `err` reply to an applied `hb`; next heartbeat ccf; read-back sees a newer own RVN | `NoFalseLossClaim` | s2, s6 |
| MC-4 | Two keys, `CacheMax = 1`, interleaved `AcqCacheGet`/`AcqCachePut` across threads | `NoEarlySteal` | s3 |
| MC-5 | `CloseBegin` copies `locks` while another thread's acquire is between write and `AcqPut`; release `ccf`/`err` | `CloseReleasesAll`, `CloseStopsThreads` | s4 |
| MC-6 | `RelReply` with `ccf` leaves the monitor running; `HbLeases` below `Safe` | `NoCallbackAfterRelease`, `NoLostWithoutWarning` | s5 |
| MC-7 | `HbUpd1` state with a slow reply to a shorter-lease heartbeat | `HandleWithinLease` | s6, s5 |
| MC-8 | `inh` acquire applied after a release with data or a second release | `NoStaleDataInherit` | s7 |

## Validation done in this phase

- Every cfg parses and starts: simulation smoke runs of s1–s7 (1–2 minutes each) and BFS on `MC.cfg`.
- `MC.cfg` BFS (MaxId 3, MaxTime 4, no close, no faults) did not finish: stopped after 7 minutes at
  21.1M distinct states, depth 45, 4.45M states queued, with no invariant violated. An earlier,
  larger run without the thread-timeliness guard reached 41M distinct states without a violation.
  The state space grows mostly from the two heartbeat loops and repeated acquire polling; Phase 3 should
  shrink `MC.cfg` further (for example one client with a background thread, `MaxCalls = 1` for the
  second thread) if it needs a finished convergence run.
- Smoke-run violations (leads for Phase 3, see brief § 6.1): `HeldIsTracked` (s1, s2),
  `HandleWithinLease` (s5), `CloseReleasesAll` (s4), `NoFalseLossClaim` (s6, after a failed read-back,
  which is by design), `NoStaleDataInherit` (s7, via a second release with data, D-14). s3 found
  nothing in its short run.
- `Trace.tla` accepts a hand-written client-level log covering acquire and a manual heartbeat, and
  rejects the same log with a wrong post-state value.
- The supplied `LockTrace.tla` accepts `traces/lossy-4-k1.ndjson`.
