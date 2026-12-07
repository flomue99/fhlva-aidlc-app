# G2-Meds Lab 4 — Break Your Own SLO: a Slow Feature Behind a Flag
- Mühleder Florian
- Mühleder Jonas
- Bergthaler Florian

## Goal

Take our service's slow feature (`health-notification-service`, flag `FEATURE_LIVE_WARNINGS`) through the
Flux delivery path (staging with k6 gate → prod canary) and find out whether our SLOs and the gate notice it.

Setup: variant A (Podman machine 11 GiB → minikube 6 GiB, staging + prod), Flux follows `main` of our fork.

## The feature

With the flag on, every `GET /notifications/warnings` first evaluates the user live: 7 sequential calls to
`beer-tracking-service` (one per day of the last week) plus database writes, then the list. Without it, the
scheduler does this every 5 minutes in the background (`WarningController.java`,
`ConsumptionEvaluationScheduler.evaluateUserLive`).

## Our SLOs in `load/slo.json`

| SLO | k6 threshold |
|---|---|
| overall error rate | `http_req_failed` < 1 % |
| request-success-rate 99 % (Lab 2) | `http_req_failed{name:notifications_list}` < 1 % |
| successfull-acknowledge-rate 99.5 % (Lab 2) | `http_req_failed{name:notifications_acknowledge}` < 0.5 % |
| list / acknowledge latency | `http_req_duration{name:…}` p95: Lab 3 500 ms → 15 ms → **400 ms** (see step 4) |

`load/script.js` contains our Lab 3 changes: the `notifications_acknowledge` step and per-step error rates.

---

## Step 1 — Build the new version and release it with the flag off

```bash
./scripts/build-images.sh v4 health-notification-service
```

```yaml
    health-notification-service:
      image:
        tag: v4          # FEATURE_LIVE_WARNINGS off (default)
```

We first pushed v4 together with the flag (step 2) and added the flag-off release afterwards as the
baseline (`45fb8d8`, `2d6930b`).

| Run | SLO p95 | `notifications_list` p50 / p95 | Requests | Gate |
|---|---|---|---|---|
| staging, v4 flag off | 15 ms | 17 ms / 199 ms | 8 | ✗ aborted after 4 s |
| staging, v4 flag off | 400 ms | 9.7 ms / 20.7 ms | 121 (full 1 min) | ✓ (after one retry) |

```text
    http_req_duration{name:notifications_list}
    ✓ 'p(95)<400' p(95)=20.66ms
    http_req_failed
    ✓ 'rate<0.01' rate=0.00%
gate ✓ [ 100% ] 00/05 VUs  1m0s  2.00 iters/s
```

**Result:** without the flag, v4 is the same product as before. With 15 ms even this release failed: the
gate starts right after the rollout, when the JVM pods are still cold (see step 4).

## Step 2 — Predict, then switch the flag on in staging

**Prediction:** `notifications_list` gets 4–5× slower (course: 8 → 31 ms). With our Lab 3 SLO
(p95 < 500 ms) the gate would not notice. So we tightened the SLO to 15 ms before the release.

```yaml
    health-notification-service:
      image:
        tag: v4
      env:
        FEATURE_LIVE_WARNINGS: "true"
```

Commit `5eaeba5`, SLO 15 ms. Flux: upgrade → gate ✗ → rollback → retry → gate ✗ → rollback →
`Stalled` (`RetriesExceeded: Failed to upgrade after 2 attempt(s)`). Staging kept the previous version.

| Attempt | Step | p50 | p95 | Errors |
|---|---|---|---|---|
| 1 (10:26) | `notifications_list` | – | 1.11 s ✗ | 0 / 2 |
| 1 | `notifications_acknowledge` | – | 53 ms ✗ | 0 / 1 |
| 2 (10:32) | `notifications_list` | 119 ms | 796 ms ✗ | 0 / 6 |
| 2 | `notifications_acknowledge` | 26 ms | 218 ms ✗ | 0 / 6 |

```text
    http_req_duration{name:notifications_acknowledge}
    ✗ 'p(95)<15' p(95)=218.03ms
    http_req_duration{name:notifications_list}
    ✗ 'p(95)<15' p(95)=796.06ms
    http_req_failed
    ✓ 'rate<0.01' rate=0.00%
level=error msg="thresholds on metrics ... were crossed; at least one has abortOnFail enabled"
```

**Was the prediction right?** The direction yes, the size no: p50 119 ms instead of ~30 ms, because the
gate measured cold pods and aborted after a handful of requests. Acknowledge got slower too, although the
flag only changes the list call: live evaluation creates warnings at once, so more are acknowledged while
the list calls write to the same tables. All requests succeeded: the feature works, it is just slow.

## Step 3 — Ship it to a subset: canary in prod with the flag on

First we promoted the `statistics-service` v2 canary from the group guide (`f06b435`), then started our
canary with the gate on in prod (`2d6930b`, SLO 400 ms):

```yaml
  test:
    enable: true
  …
    health-notification-service:
      image:
        tag: latest
      canary:
        enabled: true
        tag: v4
        replicas: 1
        env:
          FEATURE_LIVE_WARNINGS: "true"
```

The gate tests through the canary Service only, so it sees the feature at full strength:

| Step | p50 | p95 | Errors | Gate |
|---|---|---|---|---|
| `notifications_list` | 313 ms | 538 ms ✗ | 0 / 3 | ✗ rollback, retry ✗, `Stalled` |
| `notifications_acknowledge` | 51 ms | 215 ms ✓ | 0 / 3 | |

To measure what users see, we ran the canary with the gate off (`f7b537c`) and put traffic on prod
(k6 Job, profile `baseline`, 2 visits/s, 2 min; about half of the requests hit the canary):

```bash
kubectl apply -f load/k8s/job.yaml -n beer-tracker-prod
```

| Step | p50 | p95 | p99 | max | Errors |
|---|---|---|---|---|---|
| `notifications_list` | 9.6 ms | 207 ms | 983 ms | 4.37 s | 0 / 231 |
| `notifications_acknowledge` | 17 ms | 562 ms ✗ | 684 ms | 706 ms | 0 / 53 |

**Result:** the median looks like the old version (the stable half). Only the tail shows the slow canary.

## Step 4 — Make the gate catch it

Based on our prediction (~31 ms with the flag), the Lab 3 SLO (500 ms) would not catch the feature, so we
changed the SLO before the first release. We did not run the gate with 500 ms:

| SLO p95 | flag off (baseline) | flag on | Usable? |
|---|---|---|---|
| 500 ms (Lab 3, not run) | – | warm pods ~31 ms (course) would pass; our cold gate runs (538 ms – 1.11 s) only just above | no, too loose |
| 15 ms | ✗ p95 199 ms | ✗ p95 796 ms – 1.11 s | no, blocks every release |
| **400 ms** (`304f580`) | ✓ p95 20.7 ms | ✗ p95 538 ms | **yes** |

400 ms lies between the cold baseline (199 ms) and the feature (538 ms – 1.11 s).

As the guide warns, the SLO change alone did not re-run the gate: we had to change the HelmRelease (removing
the flag line in staging) to get a new release judged against the new SLO.

## Step 5 — Decide

**Ship the code, not the feature** (`6527b73`): prod runs `v4` with `FEATURE_LIVE_WARNINGS` off, canary
ended. Final state: both stages `READY True`, `health-notification-service` v4 without the feature.

Reasons:
- The tail gets up to 50× slower (p99 983 ms vs. p50 9.6 ms) for every user who opens the notifications.
- The benefit is small: warnings appear at once instead of after at most 5 minutes.
- Changing the SLO would spend the error budget on a nice-to-have.

Next step: make it faster (one summary call for 7 days instead of 7 calls, no writes on the read path),
build `v5` and release it again behind the flag.

## Step 6 — Stretch

Not done.

---

## Conclusions

- **Deploy ≠ release:** the same image `v4` passes with the flag off and fails with it on.
- **The gate only knows what it is told:** with our Lab 3 SLO (500 ms) the feature would have passed.
- **An SLO that is too strict blocks every release:** the gate measures cold pods, so 15 ms failed even the
  baseline. Set the threshold against the gate's own baseline, not against warm numbers.
- **The median hides a canary, the tail shows it:** p50 9.6 ms vs. p95 207 ms / p99 983 ms on mixed traffic.
- **Flux rolls back by itself but retries only once,** then `Stalled`. Only a commit to the HelmRelease
  starts a new attempt; a change in `load/` alone does not.
