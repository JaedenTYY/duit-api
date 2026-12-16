# Streaming Half-Space Trees in Duit

## Authority and scope

Duit implements Streaming Half-Space Trees from:

S. C. Tan, K. M. Ting and T. F. Liu, “Fast Anomaly Detection for Streaming
Data,” *Proceedings of the Twenty-Second International Joint Conference on
Artificial Intelligence (IJCAI 2011)*, pages 1511–1516.
[Original paper](https://www.ijcai.org/Proceedings/11/Papers/254.pdf).

The previous `HstInspiredAnomalyScorer` was explicitly a weighted combination of
six engineered signals with hand-written interactions and dismissal-based score
subtraction. It represented HST intuition, but it did not contain random
Half-Space Trees, node masses, reference/latest windows, or HST scoring. It has
therefore been removed from production.

The HST score is an anomaly score, not a calibrated fraud probability. An alert
means that a transaction is a behavioural deviation from the user's learned
profile. It is not proof of fraud.

## Release integrity status

PR #1 was merged into `main` as
`5a13964eeaf45c2b77ade6d1167cb9620d1b3eb8`. The
`repair-hst-release-integrity` was merged through PR #2 as
`77422a378c63d5a8a9386020b9a69cd68e8a6ead`. It corrected the resulting
migration sequence and transaction-ownership constraint; it did not replace or
roll back the HST algorithm.

No repository or GitHub deployment record shows the former HST V11 migration
being applied to a persistent database. The post-merge workflow used only a
disposable Testcontainers database, and no persistent local PostgreSQL instance
was available. The HST migration is therefore finalized as
`V10__create_anomaly_transaction_scores.sql`. Unfinished local profile-assets
work previously occupying V10 was preserved outside this branch as V12.

Flyway migrations are immutable after reaching a persistent environment. A
database that has already recorded V11 must never receive a retrospective V10;
such evidence would require a new forward-only migration instead. This
correction does not deploy to Azure or any other environment.

## Algorithm

Each user has an ensemble of fixed, data-independent binary Half-Space Trees.
For every tree and feature dimension, an initial workspace is produced exactly
from the paper's construction:

```text
s_q ~ Uniform[0, 1]
radius_q = 2 × max(s_q, 1 - s_q)
min_q = s_q - radius_q
max_q = s_q + radius_q
```

At each internal node, one dimension is selected randomly. Its current range is
split at the midpoint. Values at or below the midpoint traverse left; larger
values traverse right. Splitting continues to `max-depth`. Tree structure never
depends on transaction data and never changes as the stream evolves.

Duit makes the randomness reproducible. A stable mixing function derives the
workspace and split dimension from the model version, configured seed, tree
index, feature dimension, and compact node ID. This is equivalent to generating
a fixed random ensemble up front, while avoiding a materialized object graph.

### Initial learning

The first complete `window-size` observations populate only reference masses
(`r` in the paper). Every visited node from root through maximum depth is
incremented. These observations:

- return `coldStart = true`;
- expose a neutral API score of `0.000000`;
- never create alerts.

Observation `window-size` completes learning but is still a learning
observation. Observation `window-size + 1` is the first observation scored
against the completed reference profile.

### Scoring and updates

For a trained model, each tree follows the current feature vector from its root.
Scoring stops at the first node whose reference mass is at most `size-limit`, or
at `max-depth`. The tree contribution is the paper's mass-depth score:

```text
tree_score(x) = terminal_reference_mass × 2^terminal_depth
raw_score(x) = sum(tree_score(x) for every tree)
```

Low raw values indicate sparse regions and are therefore more anomalous. Duit's
existing API expects higher values to mean more anomalous, so it exposes:

```text
theoretical_max = tree_count × window_size × 2^max_depth
anomaly_score = clamp(1 - raw_score / theoretical_max, 0, 1)
```

The theoretical maximum follows from a terminal mass no greater than the
window size at a depth no greater than maximum depth. The normalized result is
used consistently for persistence, API responses, and alert thresholding. It is
not a probability.

The exact trained processing order is:

1. Build explanation features from pre-update user statistics.
2. Project the transaction to the bounded HST vector.
3. Score against reference masses only.
4. Compare the normalized score with the configured threshold.
5. Add the transaction's full paths to latest masses.
6. If and only if `latestSamples == window-size`, replace every reference mass
   map with the corresponding latest map and clear latest masses.
7. Update auxiliary feature statistics.
8. Persist model state and, when required, the alert.
9. Persist the transaction's processing result, including non-alerting and
   cold-start decisions, in the same row-locking transaction.

The current transaction cannot influence its own score. At a rotation boundary,
its score still uses the previous reference window; its mass participates only
in the reference profile for the next observation.

## Feature vector

The numerical vector has 11 dimensions in this stable order:

| Index | Name | Transformation |
| ---: | --- | --- |
| 0 | `amount_log_myr` | `log1p(clamp(amountMyr, 0, amountReferenceMyr)) / log1p(amountReferenceMyr)` |
| 1 | `amount_deviation` | Existing pre-update amount-deviation signal, clamped to `[0,1]` |
| 2 | `merchant_rarity` | Existing pre-update merchant-rarity signal, clamped to `[0,1]` |
| 3 | `category_rarity` | Existing pre-update category-rarity signal, clamped to `[0,1]` |
| 4 | `hour_sin_mapped` | `(clamp(sin(2πh/24), -1, 1) + 1) / 2` |
| 5 | `hour_cos_mapped` | `(clamp(cos(2πh/24), -1, 1) + 1) / 2` |
| 6 | `day_sin_mapped` | `(clamp(sin(2π(d-1)/7), -1, 1) + 1) / 2` |
| 7 | `day_cos_mapped` | `(clamp(cos(2π(d-1)/7), -1, 1) + 1) / 2` |
| 8 | `time_rarity` | Existing pre-update time-rarity signal, clamped to `[0,1]` |
| 9 | `spending_velocity` | Existing pre-update 24-hour/frequency signal, clamped to `[0,1]` |
| 10 | `gradual_drift` | Existing pre-update short/long EWMA drift signal, clamped to `[0,1]` |

The amount scale is fixed. A large future transaction is clamped rather than
changing partitions learned for older observations. All values must be finite
and inside `[0,1]`; the pure algorithm rejects invalid dimensions, NaN,
infinity, and out-of-range inputs.

Human-readable `AnomalyFeatureVector` values and reason codes remain separate
from `HstFeatureVector`. Reasons explain how a transaction differs from earlier
activity; they are not claimed to be exact mathematical feature contributions
from the ensemble.

## State and persistence

`anomaly_models.state` remains one JSONB document per user. Version 2 stores:

- `algorithm = STREAMING_HALF_SPACE_TREES`;
- `modelVersion = 2`;
- an explicit identity containing the algorithm and model version,
  deterministic tree implementation version, feature schema version, exact
  ordered feature names, projection-formula version, normalized
  `amount-reference-myr`, canonical `zone-id`, and complete tree configuration;
- samples seen, reference/latest counters, and rotation count;
- one sparse reference map and one sparse latest map per tree;
- bounded auxiliary statistics used by projection and explanations;
- bounded dismissal feedback used for later contextual alert decisions.

Node IDs use binary-heap paths (`root=1`, `left=2n`, `right=2n+1`). Only visited
nodes with positive mass are present. A completed rotation assigns latest maps
to reference and replaces latest maps with empty maps, so obsolete windows are
not retained. Inside the already row-locked service transaction, mass maps are
updated in place only along the visited paths. A normal observation therefore
does not copy or scan all stored nodes.

No recursive left/right nodes, workspace arrays, or split objects are
serialized. With `t` trees, depth `h`, and window size `ψ`, a single observation
performs at most two path traversals per tree and therefore `O(t × h)` work.
Sparse HST state is bounded by the paths visited in the reference and latest
windows, at most `O(2 × t × ψ × (h + 1))` mass entries before path sharing. It
does not scale with the theoretical `t × (2^(h+1)-1)` complete nodes or with all
historical transactions.

Auxiliary state is also bounded: recent spend retains at most 100 entries,
categories at most 100 keys, merchants at most 1,000 keys, and dismissal
signatures at most 500 keys. When a count map exceeds its bound, its
lowest-frequency deterministic entry is discarded.

Before a state is accepted, Duit validates its tree count, counters, sample
accounting, node-ID bounds, strictly positive sparse masses, root masses, and
per-window mass limits. A malformed but deserializable state is incompatible.
If even its JSON/configuration cannot be constructed safely, it is treated as
an empty legacy marker. In both cases Duit rebuilds from history; it does not
guess at repairs to arbitrary mass data.

### Durable transaction idempotency

Flyway migration `V10__create_anomaly_transaction_scores.sql` adds
`anomaly_transaction_scores`. Its primary key is `transaction_id`, and every
row records the exact transaction occurrence timestamp, user, algorithm/model
version, normalized and raw scores, threshold, cold-start and anomaly decisions,
explanation features and text, optional owner-matched alert ID, and processing
time. A result exists for every processed transaction—not only alerts.

Inside one reactive database transaction, processing now:

1. initializes and locks the user's model row with `FOR UPDATE`;
2. checks `anomaly_transaction_scores` by both transaction and user;
3. returns that original score and alert immediately on a retry, without
   projection, scoring, mass/statistic updates, or model persistence;
4. otherwise rebuilds if required, projects and scores the current transaction,
   then updates HST and auxiliary state once;
5. saves the model, optional alert, and mandatory result row atomically.

The post-lock check serializes concurrent duplicate requests for a user. If any
write fails, the reactive transaction rolls back the model, alert, and result
together. The owner-scoped alert foreign key prevents a result from referring
to another user's alert. A TimescaleDB-compatible parent uniqueness constraint
on `(id, occurred_at, user_id)` and a composite child foreign key on
`(transaction_id, transaction_occurred_at, user_id)` ensure that the source
transaction exists and has the same owner. The constraint includes the
hypertable partitioning column and uses `ON DELETE CASCADE`, so deleting a
transaction removes its processing result.

## Legacy rebuilding and bootstrap

Legacy JSON remains deserializable because all HST fields are optional at the
outer model boundary and unknown fields are ignored. A model is rebuilt when:

- the algorithm marker is absent or different;
- the model version is absent or different;
- HST state is absent;
- its complete persisted identity differs from the active identity;
- state-integrity validation fails.

Rebuild-triggering identity changes include tree count, maximum depth, window
size, size limit, seed, feature count, feature order, feature-schema or
projection version, implementation version, amount reference, and zone ID.
Changing only the alert threshold or bootstrap limit does not invalidate tree
masses. Previously persisted heuristic states and HST model version 1 therefore
both rebuild rather than being mistaken for version 2 merely because they used
11 features.

Rebuilding fetches up to `bootstrap-limit` historical transactions, selecting
the most recent bounded history and replaying it in `occurred_at ASC, id ASC`
order. For each historical transaction, Duit:

1. calculates explanation and numerical features from preceding replay state;
2. feeds the vector to HST without creating an alert;
3. updates auxiliary statistics afterward.

If fewer than `window-size` records exist, the partially learned model is
persisted and continues learning after restart. Dismissal counts are retained,
but legacy weighted statistics are never interpreted as trained HST masses.
The lock, duplicate check, rebuild, live score/update, state save, alert insert,
and processing-result insert remain inside the existing reactive transaction.

## Configuration

| Property | Default | Rationale |
| --- | ---: | --- |
| `app.anomaly.algorithm` | `streaming-half-space-trees` | Explicit production algorithm |
| `app.anomaly.hst.tree-count` | `15` | Smaller than the paper's 25-tree experiments to reduce per-user JSON and CPU on a 2-vCPU/4-GiB VM |
| `app.anomaly.hst.max-depth` | `12` | Useful partition resolution without materializing the paper's depth-15 complete trees |
| `app.anomaly.hst.window-size` | `100` | Reaches a per-user baseline sooner than the paper's generic stream window of 250 |
| `app.anomaly.hst.size-limit` | `10` | Paper's suggested `0.1 × window-size` |
| `app.anomaly.hst.threshold` | `0.95` | Conservative product cutoff for the documented normalization; requires real-data validation |
| `app.anomaly.hst.random-seed` | `1904202011` | Reproducible ensemble |
| `app.anomaly.hst.amount-reference-myr` | `10000` | Fixed bounded scale that covers ordinary consumer spending while clamping extreme values |
| `app.anomaly.hst.bootstrap-limit` | `500` | Enough for learning plus several adaptation windows without scanning all history |

Binding rejects tree counts below 1, depth outside 1–30, windows below 2,
size limits outside the strict range `0 <= size-limit < window-size`,
thresholds outside `[0,1]`, non-positive
amount references, and bootstrap limits smaller than the learning window.
Upper bounds on trees, depth, and window size protect the production VM. The
combined worst-case visited-path budget
`tree-count × window-size × (max-depth + 1)` may not exceed 250,000 entries per
window.

Changing any model-identity property intentionally triggers a historical
rebuild rather than applying incompatible masses to different tree or
projection semantics. Threshold and bootstrap-limit changes do not rebuild.

## Feedback

A dismissal records its feedback signature. Two earlier dismissals of a
matching known merchant/category signature can suppress a future contextual
alert that scores below 1.0. Large amounts, velocity, drift, missing context and
maximum-score observations remain eligible for alerts. The HST score,
threshold and tree updates retain their original values. This policy applies
to future alerts and does not modify stored resolutions.


## Deliberate deviations from the paper

The following are deliberate and documented:

1. Complete trees are regenerated deterministically by node ID instead of
   materialized recursively. Split choices remain fixed, random,
   data-independent, and seed-controlled.
2. Sparse positive masses are persisted instead of every zero-mass node.
3. The paper produces a low-is-anomalous ranking score. Duit exposes the
   documented complement normalization and a configurable threshold because
   its existing API requires a bounded high-is-anomalous value.
4. The paper assumes normalized continuous inputs. Duit defines a stable,
   domain-specific bounded feature projector and fixed amount transform.
5. Resource-conscious per-user defaults differ from the paper's experimental
   `25` trees, depth `15`, and window `250`.

Reference/latest learning, terminal conditions, depth weighting, score-before-
update ordering, and full-window replacement semantics follow the paper.

## Evaluation

Run:

```bash
./gradlew evaluateHst
```

The fixed-seed harness writes `build/reports/hst/evaluation.txt`. It includes
large amount spikes, new merchants, unusual times, velocity bursts, and gradual
drift, then compares HST with an online amount Z-score baseline. It reports the
confusion matrix, precision, recall, F1, false-positive rate, cold-start count,
average processing time, and serialized state size.

This synthetic evaluation is engineering verification only. It must not be used
as the final FYP validation or as evidence that HST is superior in production.
Later evaluation requires representative, temporally ordered receipt and
transaction datasets; anomaly labels or a defensible proxy; per-user and
cross-user slices; threshold selection on a separate validation set; drift
analysis; cold-start analysis; and review of user-confirmed/dismissed outcomes.

Database verification is separate from pure unit tests:

```bash
./gradlew databaseIntegrationTest
```

The tagged suite starts the production-compatible TimescaleDB/pgvector image,
runs the real `classpath:db/migration` Flyway chain, and exercises JSONB,
owner-scoped result reads, row locking, concurrent duplicate processing, alert
uniqueness, exact transaction timestamps, composite ownership enforcement,
transaction-delete cascading, and transactional rollback. It is not silently
disabled when Docker is unavailable: the dedicated task fails, and CI runs it
explicitly.

## Known limitations

- The threshold is validated only as a finite value in `[0,1]`; its default is
  not calibrated or validated on real Duit users. Changing it affects new
  decisions without rebuilding masses, while durable retry results retain the
  threshold and decision originally used.
- Rare legitimate purchases may trigger alerts, while coordinated or gradual
  changes can become part of a later reference window.
- HST is most effective when anomalies are rare, matching the paper's one-class
  assumption.
- Bootstrap is intentionally bounded and therefore does not reconstruct a
  user's entire lifetime profile.
- Explanations are comparisons derived from engineered signals, not exact tree
  attribution.
- A frontend label currently renders the normalized value as “Risk”; the API
  value is specifically an anomaly score and should not be interpreted as fraud
  likelihood.

## Chronological synthetic temporal replay

Run `./gradlew evaluateHst --args='build/reports/hst/temporal-v1.txt temporal-v1'`
with Java 21. The replay uses 12 independent users, a fixed seed of 54243,
210 generated days per user, different user spending scales, workday and
weekend routines, payday effects and occasional expensive normal purchases.
It processes the app's real feature extraction, state update and scorer.
Thresholds remain the deployed 0.95, historical study 0.65 and Z-score 3.0.
No threshold was fitted on this replay. Real database, external behaviour and
provider overhead are outside this measurement.

| Method | Precision | Recall | F1 | False positives over 3,578 normal expenses | FPR |
| --- | --- | --- | --- | --- | --- |
| HST deployed 0.95 | 0.1180 | 0.3008 | 0.1695 | 299 | 8.36% |
| HST prior-study 0.65 | 0.0482 | 0.9098 | 0.0915 | 2,390 | 66.80% |
| Online amount Z 3.0 | 0.6667 | 0.0902 | 0.1589 | 6 | 0.17% |

The run scored 3,711 events, including 1,200 cold events and 12 injections
during the cold phase. There are 133 total positive labels, including the
cold injections, and 3,578 normals. The first run averaged 33.335 µs per event
for feature extraction, HST and the state update on the local host. Read the
per-user and per-scenario denominators before interpreting subgroup metrics.
The original 100% recall and under-5% FPR targets remain unmet by HST on this
replay. Do not change the deployment threshold from these synthetic results.
