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

## Step 5 — Decide

**Ship the code, not the feature** (`94918b3`): `health-notification-service` `v4` without the flag in both
stages, canary ended. The prod gate stayed on and judged this release too:

```yaml
    health-notification-service:
      image:
        tag: v4
      canary:
        enabled: false
```

| Stage | `notifications_list` p50 | p95 | Requests | Gate |
|---|---|---|---|---|
| staging | 7.9 ms | 13.3 ms | 121 | ✓ |
| prod | 7.5 ms | 12.6 ms | 121 | ✓ |

Final state: both HelmReleases `READY True`, one `stable` `v4` pod each, no flag.

Reasons:
- The feature makes every notifications list 4× slower (gate, warm pods: p50 7.7 → 30.6 ms, p99 19 → 79 ms),
  for every user and every page view.
- The benefit is small: warnings appear at once instead of after at most 5 minutes (scheduler).
- It writes to the database on a read path, and its cost grows with load (7 calls to
  `beer-tracking-service` per list request).

Next step: make it faster, build `v5`, and release it again behind the flag through the same gate. We did
that in step 6.

## Step 6 — Stretch: our own feature, `FEATURE_CACHED_LIVE_WARNINGS`

Our own feature behind a flag, and at the same time the "make it faster" option from step 5: like
`FEATURE_LIVE_WARNINGS`, but the live evaluation runs **at most once per user every 60 s**
(`LIVE_WARNINGS_CACHE_SECONDS`, in memory per pod). Warnings are at most 1 minute old instead of up to 5, and
only the first list call per user and minute pays the 7 calls to `beer-tracking-service`. The cost moves from
every request into the tail. Question: does any gate notice it?

```java
        if (liveWarnings || (cachedLiveWarnings && liveEvaluationDue(userId))) {
            evaluator.evaluateUserLive(userId);
        }
```

Code in `WarningController.java` (`7a9e416`), image `v5`. Same path as steps 1–5:

| Run | Commit | `notifications_list` p50 | p95 | p99 | max | Acks | Gate |
|---|---|---|---|---|---|---|---|
| staging `v5`, flag off | `7a9e416` | 8.0 ms | 12.4 ms | 21.2 ms | 245 ms | 0 | ✓ |
| staging `v5`, flag on | `9c13f08` | 8.6 ms | 17.2 ms | 36.6 ms | 329 ms | 5 | ✓ |
| prod canary `v5`, flag on | `38a6035` | 8.2 ms | 18.1 ms | 207 ms | 711 ms | 11 | ✓ |
| prod traffic, both tracks (k6 Job, 2 min) | – | 6.9 ms | 9.9 ms | 27.2 ms | 47 ms | – | ✓ |
| prod `v5` promoted, flag on | `220f90d` | 7.9 ms | 13.6 ms | 39.5 ms | 311 ms | 5 | ✓ |

For comparison, `FEATURE_LIVE_WARNINGS` in staging (step 2): p50 30.6 ms, p95 48.8 ms, p99 78.6 ms, 121 acks.

**Prediction (before switching it on):** with 5 gate users and a 60 s cache only ~5 of 121 list requests pay
the evaluation (~4 %): p50 unchanged, p95 slightly up, p99 clearly up, gate ✓. **Correct:** p50 8.0 → 8.6 ms,
p95 12.4 → 17.2 ms, p99 21.2 → 36.6 ms. Each user acknowledges one warning (5 acks instead of 0), so the
warnings do appear.

**Would a gate have caught it?**

| Gate SLO for `notifications_list` | Measured (staging / prod canary) | Caught? |
|---|---|---|
| course placeholder p95 < 1000 ms | 17.2 / 18.1 ms | no |
| our Lab 3 SLO p95 < 500 ms | 17.2 / 18.1 ms | no |
| run 1 p95 < 400 ms | 17.2 / 18.1 ms | no |
| step 4.1 p95 < 30 ms | 17.2 / 18.1 ms | no |
| our final SLO p50 < 20 ms | 8.6 / 8.2 ms | no |
| a p99 SLO, e.g. p99 < 100 ms | 36.6 / 207 ms | only on the cold canary, not reliably |

No gate notices the feature: our median SLO by design, the p95 SLOs because only ~4 % of the requests are
slower. A p99 SLO would see it, but only by chance: with 121 requests the p99 is the second-slowest request,
and it depends mostly on whether the pod is cold.

**Decision:** we shipped it (`220f90d`): prod `health-notification-service` `v5` with
`FEATURE_CACHED_LIVE_WARNINGS: "true"`, canary ended; the prod gate passed (p50 7.9 ms, p95 13.6 ms). This
time not noticing is the right result: users get fresher warnings, and the cost is one ~25 ms evaluation
per user and minute instead of on every request. Limits: the cache is per pod (with more replicas each pod
evaluates once per user and minute) and never shrinks; a user who opens the page rarely still pays the
full evaluation on that request.

---

## Summary

| Step | Flag | SLO (`notifications_list`) | p50 | p95 | Gate |
|---|---|---|---|---|---|
| start (`latest`) | – | p95 < 500 ms | 8.1 ms | 13.3 ms | ✓ |
| 1 staging `v4` | off | p95 < 500 ms | 7.7 ms | 14.5 ms | ✓ |
| 2 staging `v4` | on | p95 < 500 ms | 30.6 ms | 48.8 ms | ✓ (not noticed) |
| 3 prod canary | on | p95 < 500 ms | 155 ms / 34 ms | 561 ms / 52.5 ms | ✗ (cold pod), retry ✓ |
| 4.1 prod canary | off | p95 < 30 ms | 10.4 ms | 113 / 94 ms | ✗ ✗ `Stalled` (wrong release blocked) |
| 4.2 prod canary | off | p50 < 20 ms | 7.9 ms | 12.2 ms | ✓ |
| 4.2 prod canary | on | p50 < 20 ms | 34.7 / 33.4 ms | 142 / 208 ms | ✗ ✗ `Stalled` (caught) |
| 5 both stages `v4` | off | p50 < 20 ms | 7.5–7.9 ms | 12.6–13.3 ms | ✓ |
| 6 staging `v5` | `CACHED_LIVE_WARNINGS` on | p50 < 20 ms | 8.6 ms | 17.2 ms | ✓ (not noticed) |
| 6 prod `v5` promoted | `CACHED_LIVE_WARNINGS` on | p50 < 20 ms | 7.9 ms | 13.6 ms | ✓ |

All runs: 0 % failed requests.

## Conclusions

- **Deploy ≠ release:** the same image `v4` passes with the flag off and is stopped with it on.
- **The gate only knows what it is told:** with our Lab 3 SLO (p95 < 500 ms) a 4× slower list passed.
- **A tight p95 blocks the wrong release:** the gate measures a freshly started pod and aborts after ~15
  requests, so a few slow first requests decide the p95. p95 < 30 ms stopped v4 even without the flag.
- **The median separates feature from noise:** p50 < 20 ms passed every release without the flag
  (7.5–10.5 ms) and stopped both releases with it (33–35 ms). We added p50 support to `script.js` for this.
- **The median hides a canary on mixed traffic, the tail shows it:** with about half of the requests on the
  canary, p50 was 19.1 ms (between both tracks), p95 44.9 ms (the canary's own value).
- **A gate can fail by chance:** in step 3 the cold canary failed the gate once (p95 561 ms after 3 requests)
  and passed on the retry. Flux's single retry hides such flaky failures.
- **What the gate does not see is a design decision:** our own cached feature (step 6) moves the cost into
  ~4 % of the requests. No median or p95 SLO notices it, and here that is the right result. A slowdown that
  hits only the tail needs a p99 SLO and many more requests than a 1-minute gate makes.
- **Flux rolls back by itself but retries only once,** then `Stalled`. Only a commit to the HelmRelease starts
  a new attempt; an SLO change in `load/` alone does not.
