# G2-Meds Lab 4 — Break Your Own SLO: a Slow Feature Behind a Flag
- Mühleder Florian
- Mühleder Jonas
- Bergthaler Florian

## Goal

Take our service's slow feature (`health-notification-service`, flag `FEATURE_LIVE_WARNINGS`) through the
Flux delivery path (staging with k6 gate → prod canary) and find out whether our SLOs and the gate notice it.

Setup: variant A (minikube 6 GiB, staging + prod), Flux follows `main` of our fork. Second run, 2026-12-07
(the first run is in `LAB4-run1.md`).

## The feature

With the flag on, every `GET /notifications/warnings` first evaluates the user live: 7 sequential calls to
`beer-tracking-service` (one per day of the last week) plus database writes, then the list. Without it, the
scheduler does this every 5 minutes in the background (`WarningController.java`,
`ConsumptionEvaluationScheduler.evaluateUserLive`).

## Our SLOs in `load/slo.json` (Lab 3)

| SLO | k6 threshold |
|---|---|
| overall error rate | `http_req_failed` < 1 % |
| request-success-rate 99 % (Lab 2) | `http_req_failed{name:notifications_list}` < 1 % |
| successfull-acknowledge-rate 99.5 % (Lab 2) | `http_req_failed{name:notifications_acknowledge}` < 0.5 % |
| list / acknowledge latency (Lab 3) | `http_req_duration{name:…}` p95 < 500 ms |

## Starting point

We reset both stages to the state after the group guide (step 9) with our Lab 3 SLOs (`e44cadf`):
staging `health-notification-service:latest`, prod everything `latest` plus the `statistics-service` v2
canary from guide step 7, gate on in staging, off in prod.

Gate on staging (reference): `notifications_list` p50 8.1 ms, p95 13.3 ms, 121 requests, 0 errors ✓.

---

## Step 1 — Build the new version and release it with the flag off

```bash
git pull
./scripts/build-images.sh v4 health-notification-service
```

```yaml
    health-notification-service:
      image:
        tag: v4
```

Commit `305fe19`. Gate on staging:

| Step | p50 | p95 | p99 | Requests | Errors |
|---|---|---|---|---|---|
| `notifications_list` | 7.7 ms | 14.5 ms | 19.0 ms | 121 | 0 |
| `notifications_acknowledge` | – | – | – | 0 | 0 |

```text
    http_req_duration{name:notifications_list}
    ✓ 'p(95)<500' p(95)=14.53ms
    http_req_failed
    ✓ 'rate<0.01' rate=0.00%
gate ✓ [ 100% ] 00/05 VUs  1m0s  2.00 iters/s
```

**Result:** the gate passes. v4 with the flag off is the same product as before (p95 14.5 ms vs. 13.3 ms).
No acknowledge requests: without the flag, the test users get no ACTIVE warning within the 1-minute gate.

## Step 2 — Predict, then switch the flag on in staging

**Prediction (before the push):** `notifications_list` gets about 4× slower (course: 8 → 31 ms), so
p95 ~30–50 ms. With our Lab 3 SLO (p95 < 500 ms) the gate **passes** and does not notice the feature.

```yaml
    health-notification-service:
      image:
        tag: v4
      env:
        FEATURE_LIVE_WARNINGS: "true"
```

Commit `343a912`. Gate on staging:

| Step | p50 | p95 | p99 | Requests | Errors |
|---|---|---|---|---|---|
| `notifications_list` | 30.6 ms | 48.8 ms | 78.6 ms | 121 | 0 |
| `notifications_acknowledge` | 8.3 ms | 12.6 ms | 46.1 ms | 121 | 0 |

```text
    http_req_duration{name:notifications_acknowledge}
    ✓ 'p(95)<500' p(95)=12.55ms
    http_req_duration{name:notifications_list}
    ✓ 'p(95)<500' p(95)=48.79ms
    http_req_failed
    ✓ 'rate<0.01' rate=0.00%
gate ✓ [ 100% ] 00/05 VUs  1m0s  2.00 iters/s
```

**Was the prediction right?** Yes. `notifications_list` is 4× slower at the median (7.7 → 30.6 ms) and
3.4× at p95 (14.5 → 48.8 ms), but far below 500 ms: the gate stays green. Side effect: the live evaluation
creates warnings at once, so every visit now also acknowledges one (121 instead of 0 requests).

## Step 3 — Ship it to a subset: canary in prod with the flag on

Prod still ran the `statistics-service` v2 canary from the group guide. We promoted it first (`0691bb8`,
guide step 9), so that only one canary runs while the gate tests through the canary Service.

Then the gate on in prod and our canary with the flag only in `canary.env` (`5c25970`):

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

Gate on prod (tests through the canary Service only):

| Attempt | `notifications_list` p50 / p95 | `notifications_acknowledge` p95 | Requests | Gate |
|---|---|---|---|---|
| 1 | 155 ms / **561 ms** | 184 ms | 3 (aborted after 1.3 s) | ✗ → rollback |
| 2 (retry) | 34 ms / 52.5 ms | 23.5 ms | 121 (full 1 min) | ✓ |

```text
attempt 1:
    http_req_duration{name:notifications_list}
    ✗ 'p(95)<500' p(95)=560.56ms
level=error msg="thresholds on metrics 'http_req_duration{name:notifications_list}' were crossed;
  at least one has abortOnFail enabled, stopping test prematurely"
attempt 2:
    http_req_duration{name:notifications_list}
    ✓ 'p(95)<500' p(95)=52.54ms
gate ✓ [ 100% ] 00/05 VUs  1m0s  2.00 iters/s
```

The first attempt failed only because the canary pod was cold: 3 requests after 1.3 s, p95 561 ms. The
retry on the warm pod passed. With 500 ms the gate does not catch the feature; it only fails by chance.

Traffic on prod, both tracks (`kubectl apply -f load/k8s/job.yaml`, profile `smoke`, 1 VU, 2 min, 113 visits,
about half of the notification requests hit the canary):

| Step | p50 | p95 | p99 | max | Errors |
|---|---|---|---|---|---|
| `notifications_list` | 19.1 ms | 44.9 ms | 64.5 ms | 1.06 s | 0 % |
| `notifications_acknowledge` | 8.0 ms | 14.4 ms | 51.2 ms | 85 ms | 0 % |

**Result:** the p50 (19.1 ms) lies between the stable pod (~8 ms) and the canary (~31 ms) and hides how
slow the canary is. The p95 (44.9 ms) shows it: it is the canary's own value. The k6 Job reports ✓
because 44.9 ms is far below 500 ms.

## Step 4 — Make the gate catch it

The gate stayed green in steps 2 and 3: the SLO (p95 < 500 ms) is far too loose for a feature that costs
~25 ms. We tightened it in two attempts.

### Attempt 1: p95 < 30 ms

`notifications_list` p95 500 → 30 ms (`31bc484`), between the gate's p95 without the flag (13–15 ms) and with
it (49–53 ms). As the guide warns, the SLO change alone did not re-run the gate, so we released the canary
again with the flag `"false"` (`87dc724`), to then switch it back on:

| Attempt | Flag | `notifications_list` p50 | p95 | Requests | Gate |
|---|---|---|---|---|---|
| 1 | off | 10.4 ms | **113 ms** | 15 (aborted after 7 s) | ✗ → rollback |
| retry | off | 10.5 ms | **94 ms** | 15 (aborted after 7 s) | ✗ → rollback, `Stalled` |

```text
    http_req_duration{name:notifications_list}
    ✗ 'p(95)<30' p(95)=113.27ms
level=error msg="thresholds on metrics 'http_req_duration{name:notifications_list}' were crossed;
  at least one has abortOnFail enabled, stopping test prematurely"
```

**Result:** the tight p95 blocks even the release **without** the feature. The gate starts right after the
rollout; the first requests to the fresh canary pod take up to 340 ms, and with only ~15 requests these
few outliers decide the p95. No p95 threshold separates the two cases reliably: a cold pod without the flag
(94–113 ms) is slower than a warm pod with it (49–53 ms). The median does separate them: ~10 ms without,
31–34 ms with the flag.

### Attempt 2: p50 < 20 ms

`script.js` only supported p95/p99 per step, so we added p50 (one line in `thresholds()`):

```js
    if (slo.p50) rules.push(rule(`p(50)<${slo.p50}`));
```

```json
    "notifications_list": { "p50": 20, "p95": 500, "errorRate": 0.01, "slo": "request-success-rate" }
```

As in attempt 1, the SLO change alone did not re-run the gate, and prod was `Stalled`. We released the
canary again, first without the flag (`fdda991`, `env: {}`), then with it (`cc88c9b`):

| Release | Flag | `notifications_list` p50 | p95 | Requests | Gate |
|---|---|---|---|---|---|
| `fdda991` | off | 7.9 ms ✓ | 12.2 ms ✓ | 121 (full 1 min) | ✓ |
| `cc88c9b`, attempt 1 | on | **34.7 ms** ✗ | 142 ms ✓ | 15 (aborted after 7 s) | ✗ → rollback |
| `cc88c9b`, retry | on | **33.4 ms** ✗ | 208 ms ✓ | 15 (aborted after 7 s) | ✗ → rollback, `Stalled` |

```text
    http_req_duration{name:notifications_list}
    ✗ 'p(50)<20' p(50)=34.67ms
    ✓ 'p(95)<500' p(95)=141.79ms
    http_req_failed
    ✓ 'rate<0.01' rate=0.00%
level=error msg="thresholds on metrics 'http_req_duration{name:notifications_list}' were crossed;
  at least one has abortOnFail enabled, stopping test prematurely"
```

Flux: upgrade → gate ✗ → rollback → retry → gate ✗ → `Stalled` (`RetriesExceeded`). Prod went back to the
canary **without** the flag (checked: `FEATURE_LIVE_WARNINGS` is no longer in the canary pod's env).

**Result:** with p50 < 20 ms the gate passes v4 without the flag (7.9 ms) and stops it with the flag
(33–35 ms), twice in a row. The median is robust against the few slow first requests of a fresh pod; the
p95 is not, with only 15 requests before the gate aborts.
