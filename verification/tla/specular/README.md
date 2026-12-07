# Specular's model of the lock client (reference)

These files come from a [Specular](https://github.com/marcbrooker/Specular) run (Run B, 2026-12-07,
run id `20261207-171815-68ff`) that started from `../LockProtocol.tla` and extended it to the parts our model
leaves out: the client's `locks` map, session monitors and their registry, the `notMyLocks` observation cache,
`close()`, lock data, more than one key, and the program counter of each thread.

**They describe the client as it was before the fixes in commits `2ba5033` to `862e202`** (commit
`b7cfee1`'s source). Run against today's code they model behavior that no longer exists. They are kept as the
record of what Specular found and as the starting point for the next Specular run, which should re-model the
fixed code (see `../../../docs/verification.md`, "Specular").

| File | What it is |
|---|---|
| `base.tla` | The extended model (pre-fix code) |
| `MC.tla`, `MC.cfg` | Model-checking instance |
| `MC_hunt_s*.cfg` | One configuration per scenario Specular hunted (s1 same-key acquisitions, s2 heartbeat loop, s3 skip-wait cache, s4 close, s5 session monitor, s6 SDK retries, s7 lock data) |
| `Trace.tla`, `Trace.cfg`, `TraceInv.cfg` | Specular's trace validation for its own harness's logs |
| `hunt_summary.tsv` | Which invariant each hunt violated |
| `defect-ledger.json` | Specular's 17 candidates (D-1 to D-17) |
| `brief-coverage.md` | Specular's account of what the model covers |

What became of each candidate is in `../../../bugs/README.md`.
