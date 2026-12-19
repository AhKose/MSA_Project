# What Changes When the Coding Agent Changes?

## An Exploratory Study of Microservice Evolution

[Project overview](https://github.com/AhKose/MSA_Project/tree/main) · [Exact baseline](https://github.com/AhKose/MSA_Project/tree/baseline-v0) · [Verify the results](#inspecting-the-evidence)

This branch contains the task prompts, evaluation protocols and recorded results for an application with three microservices. Its history is separate from the application branches.

| Development path | Branch | Cancellation | Recovery | Event versions |
|---|---|---|---|---|
| Claude Code continuation | [claude-r1](https://github.com/AhKose/MSA_Project/tree/claude-r1) | [claude-r1-T1](https://github.com/AhKose/MSA_Project/tree/claude-r1-T1) | [claude-r1-T2](https://github.com/AhKose/MSA_Project/tree/claude-r1-T2) | [claude-r1-T3](https://github.com/AhKose/MSA_Project/tree/claude-r1-T3) |
| Claude Code continuation | [claude-r2](https://github.com/AhKose/MSA_Project/tree/claude-r2) | [claude-r2-T1](https://github.com/AhKose/MSA_Project/tree/claude-r2-T1) | [claude-r2-T2](https://github.com/AhKose/MSA_Project/tree/claude-r2-T2) | [claude-r2-T3](https://github.com/AhKose/MSA_Project/tree/claude-r2-T3) |
| Switch to Codex | [codex-r1](https://github.com/AhKose/MSA_Project/tree/codex-r1) | [codex-r1-T1](https://github.com/AhKose/MSA_Project/tree/codex-r1-T1) | [codex-r1-T2](https://github.com/AhKose/MSA_Project/tree/codex-r1-T2) | [codex-r1-T3](https://github.com/AhKose/MSA_Project/tree/codex-r1-T3) |
| Switch to Codex | [codex-r2](https://github.com/AhKose/MSA_Project/tree/codex-r2) | [codex-r2-T1](https://github.com/AhKose/MSA_Project/tree/codex-r2-T1) | [codex-r2-T2](https://github.com/AhKose/MSA_Project/tree/codex-r2-T2) | [codex-r2-T3](https://github.com/AhKose/MSA_Project/tree/codex-r2-T3) |

All four runs began at [`baseline-v0`](https://github.com/AhKose/MSA_Project/tree/baseline-v0) (`013bd4f37df0fe500faadf9768a0affa63c5de7d`). Use this tag to check out the exact release. The `main` branch carries the project overview. Each later task builds on the preceding commit in that run. The [manifest](study-commits.csv) records the exact commit, parent, prompt digest and cumulative check count. The four trajectories are the units of comparison.

## AI coding agent attribution

Claude Code generated the shared V0 application. The V0 commit credits Claude Opus 5.5. The table identifies the agent that implemented each subsequent task in the four runs.

| Branches | Tasks | Coding agent | Recorded model ID | Reasoning effort |
|---|---|---|---|---|
| `claude-r1`, `claude-r2` | T1, T2, T3 | Anthropic Claude Code | `claude-opus-5-5` | high |
| `codex-r1`, `codex-r2` | T1, T2, T3 | OpenAI Codex | `gpt-6.2-sol` | high |

The [run records](results/metrics/usage.csv) link each task snapshot to the model used. The Git author name `Research Artifact` identifies the local identity used to record the snapshots. The attribution above applies to application development only.

## Reading the results

| Scenario | Runs | T3 checks per run | Mean agent minutes for T1–T3 | Service tests, T3 | Service and system tests, T3 |
|---|---:|---:|---:|---:|---:|
| Continuation | 2 | 60/60 | 56.8 | 70.15% | 92.27% |
| Transition | 2 | 60/60 | 34.1 | 39.93% | 91.71% |

Percentages refer to executable production Java lines. At V0, service tests reached 37.64% and the union reached 89.16%. The share reached only during system testing was 51.52% at V0, 22.12% at T3 under continuation and 51.78% after the switch. The combined analysis was post hoc. Coverage measures execution and cannot establish equivalent fault detection. The two configurations also differ in model and tooling. These observations do not isolate a causal switching effect.

* **RQ1.** [External checks](results/checks.csv) include 10 checks at T1, 31 at T2 and 60 at T3 per run. The 404 rows include repeated regression checks. The [negative control](results/baseline-control.csv) contains an expected failure because V0 lacks cancellation. [UI observations](results/ui.csv) are separate.
* **RQ2.** [Service interactions](results/metrics/architecture.csv), [HTTP operations](results/metrics/operations_http.csv) and [per-run source locations](results/final-by-run.csv) describe the change footprint and implementation decisions.
* **RQ3.** [Java metrics](results/metrics/java.csv) distinguish production and test code. Select scope main and module all for a production system total. Do not sum overlapping scopes. [Definitions](results/methods.json) document the counters.
* **RQ4.** [Coverage by run](results/coverage/runs.csv), [scenario means](results/coverage/means.csv), [service breakdown](results/coverage/services.csv) and [attempts](results/coverage/attempts.csv) cover the supplementary analysis. For the Notifications table select T3 and module notifications. Compare changed_local and changed_combined to changed_total. The original snapshots_summary.csv coverage fractions use service tests alone. Coverage CSV fields ending in _pct use a 0–100 scale. The external checks do not contribute to these measurements.
* [Invocation records](results/metrics/usage.csv) report elapsed time and provider-specific token fields. The interrupted Claude R2 T3 attempt and the quota wait were excluded. Its replacement resumed at the T2 boundary. One initial T2 proxy run failed before fault injection and was repeated after fixing the fixture on the unchanged commit. The Codex CLI changed between T1 and T2.

## Inspecting the evidence

Use Python 3.9 or newer in this directory. The verification script reads the saved data without starting Docker or invoking a coding agent.

```text
python verify.py
```

For Git verification, use a full clone with all tags and remote branches. Switch to `study-artifact` and run the following commands.

```text
python verify.py --git
git log --oneline baseline-v0..origin/claude-r1
git diff --stat claude-r1-T1 claude-r1-T2
```

The verifier checks the frozen baseline tag, each task tag and its parent commit, and all four final branch tips against the recorded SHAs. It also checks that `origin/main` descends from the baseline and that its tree matches V0 outside the root README.md. After a documentation update, refresh the remote branches with `git fetch origin` before checking an existing clone.

The [task prompts](tasks/) preserve the original bytes. The [evaluation directory](evaluation/) contains assertions, frozen schemas, the Inventory fault proxy and T2/T3 protocols for inspection. The test scripts assume isolated, provisioned local stacks and include local demo credentials. They are not a standalone deployment runner. Use disposable environments for any independent tests.

This export supports inspection and re-aggregation of the recorded results. It excludes raw sessions, private environment settings, build directories and the full local measurement environment. The study-artifact branch archive contains only this evidence tree. Fetch the four code branches and tags to access the application histories.
