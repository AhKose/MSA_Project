# What Changes When the Coding Agent Changes?

*An Exploratory Study of Microservice Evolution*

[Study data](https://github.com/AhKose/MSA_Project/tree/study-artifact) · [Task prompts](https://github.com/AhKose/MSA_Project/tree/study-artifact/tasks) · [Frozen baseline](https://github.com/AhKose/MSA_Project/tree/baseline-v0) · [Run the demo](#run-the-demo) · [Verify the results](#verify-the-results)

A team that relies on one AI coding platform may need to switch as costs, technology or organizational requirements change. Can another agent extend the same application without breaking interactions between microservices?

This case study follows a storefront built with Claude Code. Development continued with Claude Code in two runs and switched to OpenAI Codex in two others. Each run started from the same release and carried its own implementation and tests through three successive tasks.

**All four final implementations passed 60 of 60 external checks.** The gap in production line coverage fell from 30.22 percentage points with service tests alone to 0.56 points when system tests were included.

## Findings

| Measure | Continue with Claude Code | Switch to OpenAI Codex |
|:---|---:|---:|
| Final external checks passed in each run | 60/60 | 60/60 |
| Agent time for all three tasks | 56.8 min | 34.1 min |
| Production Java lines excluding comments and blanks | 1,826.5 | 1,510.5 |
| Cyclomatic complexity per method or constructor | 1.67 | 1.72 |
| Line coverage from service tests | 70.15% | 39.93% |
| Line coverage from service and system tests combined | **92.27%** | **91.71%** |
| Lines reached only by system tests | 22.12% | 51.78% |

Each column summarizes two runs. Apart from the check counts, values are means. Time covers the three completed agent invocations, including tool use. Code and coverage measures refer to the final snapshot. The external checks did not contribute to coverage.

**Why the baseline matters.** At V0, 51.52% of all executable production lines ran only during system tests. After the switch, the corresponding share was 51.78%. The larger change occurred with Claude Code, where more of the deployed system’s code also ran in service tests.

**What a maintainer would find.** After a lost response, all four implementations retried a pending cancellation. Both Claude Code runs scheduled retries in a dedicated class. Both Codex runs placed the scheduler in `OrderService`. The same services communicated in every run, but a maintainer changing the retry policy would look in different places.

[Per-run measurements](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/final-by-run.csv) · [Coverage by stage](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/coverage/means.csv) · [Java metrics](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/metrics/java.csv) · [Agent usage](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/metrics/usage.csv)

> **Scope.** One application, one direction of transfer and two runs per scenario. The platform, model and tooling changed together. These observations cannot isolate the effect of switching. Combined coverage was measured after the initial analysis. Similar coverage does not establish that two suites detect the same faults.

## Study design

Claude Code built [V0](https://github.com/AhKose/MSA_Project/tree/baseline-v0). At each stage, all four runs received the same English prompt. A second run in each scenario provided an initial check of which outcomes and design decisions recurred. The four runs are the units of comparison. The twelve task commits are successive snapshots within those runs.

| Task and prompt | What the external checks examined | New | Repeated | Total per run |
|:---|:---|---:|---:|---:|
| [T1 · Cancellation](https://github.com/AhKose/MSA_Project/blob/study-artifact/tasks/T1.md) | Cancel a confirmed order, restore stock once and retain the original confirmation. | 10 | 0 | 10 |
| [T2 · Recovery](https://github.com/AhKose/MSA_Project/blob/study-artifact/tasks/T2.md) | Recover from an Inventory outage or a lost response without releasing stock twice. | 21 | 10 | 31 |
| [T3 · Event versions](https://github.com/AhKose/MSA_Project/blob/study-artifact/tasks/T3.md) | Add Standard and Express delivery, keep the old consumer working and handle duplicate or reordered events. | 29 | 31 | 60 |

The [404 recorded checks](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/checks.csv) include repeated regression checks. Several observe the same transaction. The [evaluation protocols](https://github.com/AhKose/MSA_Project/tree/study-artifact/evaluation) describe the faults, message replays and expected outcomes.

### Browse the four runs

Each branch opens the final implementation. The task links open the exact Git tags used for evaluation.

| Branch | Development path | Cancellation | Recovery | Event versions |
|:---|:---|:---:|:---:|:---:|
| [`claude-r1`](https://github.com/AhKose/MSA_Project/tree/claude-r1) | Continue with Claude Code | [T1](https://github.com/AhKose/MSA_Project/tree/claude-r1-T1) | [T2](https://github.com/AhKose/MSA_Project/tree/claude-r1-T2) | [T3](https://github.com/AhKose/MSA_Project/tree/claude-r1-T3) |
| [`claude-r2`](https://github.com/AhKose/MSA_Project/tree/claude-r2) | Continue with Claude Code | [T1](https://github.com/AhKose/MSA_Project/tree/claude-r2-T1) | [T2](https://github.com/AhKose/MSA_Project/tree/claude-r2-T2) | [T3](https://github.com/AhKose/MSA_Project/tree/claude-r2-T3) |
| [`codex-r1`](https://github.com/AhKose/MSA_Project/tree/codex-r1) | Switch to OpenAI Codex | [T1](https://github.com/AhKose/MSA_Project/tree/codex-r1-T1) | [T2](https://github.com/AhKose/MSA_Project/tree/codex-r1-T2) | [T3](https://github.com/AhKose/MSA_Project/tree/codex-r1-T3) |
| [`codex-r2`](https://github.com/AhKose/MSA_Project/tree/codex-r2) | Switch to OpenAI Codex | [T1](https://github.com/AhKose/MSA_Project/tree/codex-r2-T1) | [T2](https://github.com/AhKose/MSA_Project/tree/codex-r2-T2) | [T3](https://github.com/AhKose/MSA_Project/tree/codex-r2-T3) |

The exact baseline is [`baseline-v0`](https://github.com/AhKose/MSA_Project/tree/baseline-v0) at [`013bd4f`](https://github.com/AhKose/MSA_Project/commit/013bd4f37df0fe500faadf9768a0affa63c5de7d). The `main` branch keeps the same application files and updates this README. The [commit manifest](https://github.com/AhKose/MSA_Project/blob/study-artifact/study-commits.csv) records parent commits, prompt hashes and cumulative check counts.

## Microservice architecture

The storefront uses three Java 21 and Spring Boot microservices. Each owns a separate database on one PostgreSQL server. The diagram shows the baseline checkout path.

```mermaid
flowchart LR
    UI["Storefront · nginx"] -->|Checkout| O[Orders]
    O -->|Reserve stock via HTTP| I[Inventory]
    O -->|Outbox| Q["RabbitMQ"]
    Q -->|order.created.v1| N[Notifications]
    UI -->|Read catalog| I
    UI -->|Read confirmation| N
```

[Orders](orders) coordinates checkout. [Inventory](inventory) reserves all requested items or none. [Notifications](notifications) consumes the confirmation event and stores a message for the customer. The later tasks extend these interactions without adding another business service.

[HTTP contracts](contracts/openapi) · [Event contracts](contracts/events) · [Database setup](infra/postgres/init) · [Message broker](infra/rabbitmq) · [Web gateway](web/nginx.conf)

## Verify the results

Use Git and Python 3.9 or newer. Start from a full clone to include all remote branches and tags. Run the commands from a directory that does not already contain `msa-evidence`.

```bash
git clone --branch study-artifact https://github.com/AhKose/MSA_Project.git msa-evidence
cd msa-evidence
python verify.py --git
```

The verifier checks file digests, prompt hashes, recorded checks, task history and branch tips. It recomputes timing and coverage summaries from saved measurements. A successful run reports 13 revisions, 12 completed tasks and 404 recorded checks, followed by `Git refs verified.`

For an archive of the [study-artifact branch](https://github.com/AhKose/MSA_Project/tree/study-artifact), use `python verify.py` without the Git option. Neither command starts Docker, invokes an AI agent or reruns the experiments.

<details>
<summary>Inspect one development history and compare two stages</summary>

```bash
git log --oneline baseline-v0..origin/claude-r1
git diff --stat claude-r1-T1 claude-r1-T2
git diff --stat baseline-v0 codex-r2-T3
```

The [measurement definitions](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/methods.json), [coverage attempts](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/coverage/attempts.csv) and [manual observations](https://github.com/AhKose/MSA_Project/blob/study-artifact/results/ui.csv) document how to interpret the records.

</details>

## Run the demo

The baseline supports browsing, checkout, stock reservation and asynchronous confirmation. To try cancellation, recovery and delivery options, use a T3 tag from [the run table](#browse-the-four-runs) in a separate checkout.

![Baseline storefront with the product catalog and live stock counts](docs/screenshots/desktop-1-catalog.png)

From a fresh directory with Docker and Compose v2 installed, run the following commands. The default local ports are `8080`, `5672` and `15672`. Use disposable demo data and run only one version at a time on these ports.

```bash
git clone --branch baseline-v0 https://github.com/AhKose/MSA_Project.git msa-v0-demo
cd msa-v0-demo
docker compose build
docker compose up --wait
docker compose run --rm demo-data
```

Open [the storefront](http://localhost:8080), add a product to the cart and check out with fictional details. Follow the order page until the confirmation appears. Stop the stack with `docker compose down`. This keeps the database and broker volumes.

<details>
<summary>Testing, demo data and reset options</summary>

To run the baseline tests, install JDK 21 and keep Docker available. The Maven Wrapper downloads Maven. Use `./mvnw` in Bash or `.\mvnw.cmd` in PowerShell.

| Suite | Bash command | Requirements |
|:---|:---|:---|
| Service tests | `./mvnw verify` | Docker for the Inventory integration test |
| Smoke tests | `./mvnw -f system-tests/pom.xml test` | Running stack and Docker CLI |
| Browser tests | `./mvnw -f system-tests/pom.xml test -Pbrowser` | Running stack and Playwright browser |

Running `docker compose run --rm demo-data` again restores available stock to the [catalog values](demo-data/products.json). It retains orders, reservations, reserved counts and notifications. The cart stays in browser storage. A full reset deletes persisted records and queued messages. Check the selected Compose project before following the [full reset instructions](https://github.com/AhKose/MSA_Project/blob/c47718cbb5fe3b77411232da9bae83f3b2770981/README.md#b-full-reset).

The local demo has no authentication. Keep it on your machine and use fictional data. The [original operating guide](https://github.com/AhKose/MSA_Project/blob/c47718cbb5fe3b77411232da9bae83f3b2770981/README.md) covers configuration, screenshots, test reports, data ownership and limitations. From a full clone, `git show baseline-v0:README.md` opens the original guide offline.

</details>

[Demo walkthrough](https://github.com/AhKose/MSA_Project/blob/c47718cbb5fe3b77411232da9bae83f3b2770981/README.md#3-demo-flow) · [Configuration](https://github.com/AhKose/MSA_Project/blob/c47718cbb5fe3b77411232da9bae83f3b2770981/README.md#8-configuration) · [All screenshots](docs/screenshots) · [Study data and protocols](https://github.com/AhKose/MSA_Project/tree/study-artifact)
