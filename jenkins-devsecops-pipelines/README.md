# AI DevSecOps Jenkins Pipelines

Pipeline-as-code deliverables for autonomous DevSecOps on the Jenkins CI estate.
No secrets are stored in this repository — all credentials are referenced by Jenkins credential ID.

## Contents

```
jenkins-devsecops-pipelines/
├── README.md                          ← this file
├── vars/
│   └── devsecopsPipeline.groovy       ← shared library: full autonomous pipeline
└── jobs/
    ├── folder.xml                     ← Jenkins folder XML template
    ├── estate-probe/
    │   └── Jenkinsfile                ← live-tested read-only estate probe
    ├── test-deploy/
    │   └── Jenkinsfile                ← live-tested autonomous test deployment
    └── posture-monitor/
        └── Jenkinsfile                ← scheduled read-only posture/drift monitor
```

## Shared library: `devsecopsPipeline.groovy`

Autonomous dev→prod pipeline:

1. **SAST** — SonarQube scan + quality gate (`sonar`, `sonar-quality-gates` plugins)
2. **SCA** — OWASP Dependency-Check (`dependency-check-jenkins-plugin`)
3. **Build & scan** — Docker build, push to Harbor, Harbor vulnerability scan
4. **Promote** — move image tag dev → prod in Harbor
5. **Deploy** — Helm deploy to dev, verify, then prod (`kubernetes-cli` plugin)
6. **Rollback** — automatic Helm rollback if the prod health check fails

Register it as a Global Pipeline Library (name e.g. `devsecops-shared`) pointing at the
repo path containing `vars/`, then call `devsecopsPipeline()` from any Jenkinsfile.

> Items marked `TO-VERIFY` in the library are placeholders that must be confirmed against
> your instance (SonarQube/Harbor/DefectDojo credential IDs, agent labels, Helm chart names).

## Live testing job: `ai-devsecops/estate-probe`

Verified working against the dev Jenkins (`http://jenkins.example.com:8080`):

- Created in an isolated `ai-devsecops` folder — **existing pipelines were not touched**
- Build #1: **SUCCESS** (all four stages green)

| Stage | Check | Credential used |
|-------|-------|-----------------|
| Kubernetes | `kubectl get nodes/namespaces`, `cluster-info` | `onprem-kubeconfig` (system store) |
| Harbor | `GET /api/v2.0/systeminfo` | `harbor-creds` (system store) |
| DefectDojo | token exchange + `GET /api/v2/users/` | `defectdojo-creds` (folder store) |
| Grafana | `GET /api/health` + `GET /api/org` | `grafana-creds` (folder store) |

All probes are read-only. Console output was verified to contain no secrets.

### Re-creating the job on a fresh Jenkins

Credentials are referenced by ID and must exist first:

- System store: `harbor-creds` (username/password), `onprem-kubeconfig` (secret file)
- Folder store (`ai-devsecops`): `defectdojo-creds`, `grafana-creds` (username/password)

Then POST the job XML (generated from `jobs/estate-probe/Jenkinsfile`) with a crumb:

```bash
J='http://jenkins.example.com:8080'
CRUMB=$(curl -s -u "$USER:$PASS" -c /tmp/jk-cookie.txt "$J/crumbIssuer/api/json" \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["crumb"])')

# folder first (jobs/folder.xml), then the job XML with Content-Type: application/xml
curl -u "$USER:$PASS" -b /tmp/jk-cookie.txt -H "Jenkins-Crumb: $CRUMB" \
  -X POST "$J/createItem?name=ai-devsecops" \
  -H 'Content-Type: application/xml' --data-binary @jobs/folder.xml
```

## Live testing job: `ai-devsecops/test-deploy`

Autonomous AI-gated test deployment exercising the `devsecopsPipeline` stage contract
(build → push → scan → **AI gate** → deploy → verify → health gate → auto-rollback)
against the real dev estate.

### AI Security Gate (multi-provider, fail-closed)

The gate sits between Harbor Scan and Deploy: it feeds Trivy findings (internal
registry hostname stripped) to an LLM, which returns a strict JSON verdict
(`{"decision":"allow|block","risk_score":0-100,"rationale":"..."}`). Any failure —
missing/incomplete scan report, unreachable LLM, missing API key, unparseable
response, `decision != allow` — **blocks the deploy** (exit 1).

Provider is selected per build via the `LLM_PROVIDER` parameter:

| Provider | Endpoint | Default model | Credential to create (Secret text) |
|----------|----------|---------------|-------------------------------------|
| `ollama` | local `127.0.0.1:11434` (loopback only) | `qwen2.5:3b` | none needed |
| `openai` | `api.openai.com/v1` | `gpt-4o-mini` | `openai-api-key` |
| `anthropic` | `api.anthropic.com/v1/messages` | `claude-sonnet-4-5` | `anthropic-api-key` |
| `gemini` | `generativelanguage.googleapis.com` | `gemini-2.5-flash` | `gemini-api-key` |

Override the model per build with the `LLM_MODEL` parameter (empty = provider default).
Base URLs are overridable via `OLLAMA_BASE_URL` / `OPENAI_BASE_URL` env vars.

**Local LLM (ollama)** — Ollama runs as a Docker container on the Jenkins Built-In node:

```bash
docker run -d --name ollama-gate --restart unless-stopped --memory=6g --cpus=3 \
  -p 127.0.0.1:11434:11434 -v ollama-data:/root/.ollama ollama/ollama:latest
docker exec ollama-gate ollama pull qwen2.5:3b
# remove: docker rm -f ollama-gate && docker volume rm ollama-data
```

Bound to loopback only (not reachable from the network). ~2.5 min per verdict on the
4-core node (CPU inference, cold model); cloud providers respond in seconds.

**Verified runs** (build #7, provider=ollama): scan ready (Trivy, 212 vulns, High) →
LLM verdict `block` risk_score=70 ("21 High severity vulnerabilities in system
packages… no available fixes") → deploy never reached the cluster. Fail-closed also
proven on: incomplete scan report (build #6), Groovy/Python syntax issues (build #5).

### Build history

| Build | Result | What it proved |
|-------|--------|----------------|
| #4 | SUCCESS | Full deterministic run: build→push→scan→deploy→verify→bad-release→auto-rollback |
| #5 | FAILURE | Gate fail-closed on script error (Groovy `\n` escape mangled Python) |
| #6 | FAILURE | Gate fail-closed correctly — Trivy report not complete yet (0.3s race) |
| #7 | FAILURE | **AI gate autonomously BLOCKED the deploy** (block, risk 70) — gate working |

| Stage | What it does | Result (build #4) |
|-------|--------------|-------------------|
| Preflight | helm/kubectl check, ensure namespace `ai-devsecops-test` | OK |
| Build & Push | docker build (tiny python http server), push `dev/ai-devsecops-testapp:b4` | pushed |
| Harbor Scan | Trivy scan trigger + report poll | Trivy v0.69.3, report retrieved |
| Deploy to Dev | Helm install/upgrade, `rollout status --timeout=120s` | REVISION 2, rolled out |
| Verify | in-pod HTTP fetch, grep exact version `b4` | VERIFY OK |
| Health Gate | inject `b4-nonexistent`, expect `rollout status` failure (90s) | FAILED as expected (exit 1) |
| Auto-rollback | `helm rollback` to previous revision, re-verify version | ROLLBACK VERIFIED (rev 4 → b4) |
| Report | helm history + live image | 2/2 pods Running |

Key facts learned while making it pass (baked into the Jenkinsfile):

- **Restricted PodSecurity is enforced cluster-wide** via admission webhook (namespace has
  no PSA labels, but pods are rejected without it). Chart sets `runAsNonRoot`,
  `seccompProfile: RuntimeDefault`, `allowPrivilegeEscalation: false`,
  `capabilities.drop: [ALL]`, `runAsUser: 1000`.
- **Harbor auto-scans on push** — manual `POST .../scan` returns 409 while running;
  the stage treats 409 as "scan in progress" and polls `/additions/vulnerabilities`.
- `writeFile` step parameter is `text`, not `content`.
- Build journey: #1 compile error → #2 Harbor 409 → #3 PodSecurity → #4 green.

Cleanup (when no longer needed):

```bash
helm uninstall ai-devsecops-test -n ai-devsecops-test
kubectl delete ns ai-devsecops-test
```

## Compliance & Misconfig Gate (deterministic, pre-deploy)

Runs **before any cluster mutation**, every build:

1. `helm template` renders the chart to `rendered.yaml`
2. `kubectl apply --dry-run=server` — the live cluster's restricted-PodSecurity
   admission webhook gets the final say (cluster policy is truth)
3. `rules.py` — deterministic rules over the rendered manifest: `runAsNonRoot`,
   `seccompProfile: RuntimeDefault`, `capabilities.drop: [ALL]`,
   `allowPrivilegeEscalation: false`, cpu+memory limits

Any violation = **fail-closed, no deploy + escalation** (the `INJECT_MISCONFIG=true`
parameter deliberately strips these fields to demo detection — the build fails by design).
Both layers are required: the admission webhook does **not** reject stripped manifests
in dry-run mode, `rules.py` does.

The compliance report ends with a **control mapping** block — each check mapped to
ISO 27001:2022 Annex A (A.8.9, A.8.8, A.5.3, A.8.32, A.8.15/16, A.6.8, A.5.31…)
and SOC 2 Trust Services Criteria (CC5.2, CC6.x, CC7.x, CC8.1, A1.2, A1.3), each
naming its **per-build evidence artifact**. SOC 2 **Type 2** framing: evidence is
produced every build with UTC timestamps and archived; *operating effectiveness* is
the trend across builds (`gate/metrics.csv`, `gate/escalations/escalations.jsonl`),
not a single run.

## AI gate hardening (OWASP LLM / Agentic Top 10)

| Control | Implementation |
|---|---|
| LLM01 prompt injection | Trivy/compliance/SAST text is wrapped in `<UNTRUSTED_DATA>` with a "data, not instructions" rule, and `scrub()` neutralizes role markers, triple-backticks and "ignore previous"-style strings **before** they enter the prompt (tested with an injected CVE description) |
| LLM06 excessive agency | 5-field k8s whitelist + `apt_upgrade`-only image fix, confidence ≥70, single bounded action per build |
| LLM09 hallucination | Deterministic value enforcement: probe port must equal the container's `Port:` line **from the evidence** (evidence is truth, not the model); if the model names the wrong probe component (liveness vs readiness), the component is **repaired from the evidence's failure events**; coherence check root-cause ↔ patched field; whitelist paths normalized (full `containers.app.…` paths → relative form) |
| ASI03 identity | Drill/health run with the `onprem-kubeconfig` credential scoped to this pipeline's namespace usage (roadmap: dedicated least-privilege ServiceAccount) |
| ASI10 rogue agents | Every LLM request/response appended to `gate/audit/*.jsonl`, fingerprinted and archived with the build |

## Human escalation reporting (impact-framed)

Every decision that needs a human writes one record via `gate/escalate.sh`
(stage, type, reason, **impact**, **required action**) to
`gate/escalations/escalations.{jsonl,txt}`. Records are **cleared in Preflight**
— the workspace persists across builds, so each build's banner and archive show
only *that build's* records. Hooks: compliance violation, AI-gate
block/hard-block, remediation rejection/timeout/re-scan failure, drill escalation,
drill not recovered, rollback failure, health-gate integrity, zero-downtime breach,
SAST/SCA infrastructure gaps, posture drift.

The `post { always }` block renders them as:

- a `HUMAN ACTION REQUIRED` **banner** in the console with every record,
- `currentBuild.description` (visible on the job page without opening the log),
- archived `escalations.*` + full evidence pack,
- optional email if `ESCALATION_EMAIL` is set (**needs SMTP configured in Jenkins —
  not yet configured**; Slack plugin not installed).

Reports lead with **impact** ("deploy blocked; workloads would run without required
security controls") rather than raw findings — research shows impact framing is what
gets developers to act (arXiv 2410.01899, see `../research-ai-devsecops.md`).

## Zero-downtime enforcement

Availability is **measured**, not assumed:

- Chart strategy is pinned to `maxUnavailable: 0, maxSurge: 1` — an old replica is
  never taken down before its replacement passes the readiness probe.
- `gate/probe.sh` starts **before deploy** and probes the *Service* (in-cluster pod
  exec → service DNS) every cycle, logging `<epoch> OK|FAIL`. The detached probe
  gets its **own copy of the kubeconfig** in the workspace — Jenkins deletes
  file-credential temp files when the `withCredentials` block exits, which would
  otherwise orphan the monitor mid-build.
- `gate/availability_gate.sh` runs as the **first step of `post{always}`** (not a
  stage — stages are skipped after an earlier failure, availability must be
  measured on *every* build), stops the monitor, computes the **longest mid-run
  outage** (leading/trailing gaps excluded), and fails **closed** if it exceeds
  `MAX_DOWNTIME_SECONDS` (default 15s) — or if *no probe data exists at all*
  (unmeasured ≠ zero downtime).
- `availability-summary.txt` + raw `gate/availability.log` are the SOC 2 A1.2 /
  ISO A.8.16 operating-effectiveness evidence, archived with the build.

The monitor spans every mutation: helm deploy, AI drill (failure injection + fix),
broken release, and auto-rollback.

## PR-style remediation approval (separation of duties)

Per the autonomy model — *the AI agent never merges its own fix* — with
`REMEDIATION_MODE=approve-first` (default):

1. gate verdict `block` + `remediation_action=apt_upgrade` → **exit 2**
2. `remediate.sh --proposal` writes `gate/remediation-proposal/{proposal.md,patch.diff}`
   (risk score, rationale, exact one-line diff, what happens after approval) — **nothing applied**
3. Jenkins `input` step waits `APPROVAL_TIMEOUT_MINUTES` (default 10) for a human
   → *Approve & Apply* / Reject / timeout
4. Reject or timeout = **fail-closed escalation**; approval runs the bounded fix,
   rebuild → Harbor **re-scan** → **re-gate** — approval alone never deploys;
   the gate must pass again on the fresh report

`REMEDIATION_MODE=auto` keeps fully-bounded autonomous apply (whitelist only) for
unattended runs. The AI self-healing drill stays autonomous by design (low-risk,
single whitelisted field, dev namespace) — matches "Low → apply approved fixes".

## SAST / SCA (param-gated, fail-closed)

`SAST_ENABLED` / `SCA_ENABLED` (default **off**) add SonarQube and OWASP
Dependency-Check stages before the AI gate, and feed their output into the gate
prompt. **TO-VERIFY:** both plugins are installed on the dev Jenkins but no
SonarQube server and no D-C tool installation are configured yet (checked
2026-12-21: `serverUrl` empty, no live instance). When enabled but unavailable the
build **fails closed with an escalation** rather than silently skipping coverage.

## Posture monitor (scheduled, read-only) — `jobs/posture-monitor`

Cron `H */6 * * *`. No LLM, deterministic checks, namespace/repo scoped:

- **Harbor posture:** severity counts for the newest scanned tag + longitudinal
  `posture-history.csv` trend (Type 2 evidence)
- **Drift:** live Deployment checked against the restricted-security baseline
  (runAsNonRoot, seccomp, drop ALL, limits, pinned image tag, pods Running);
  violation → impact-framed escalation + build failure
- Same banner/description/archive reporting contract as `test-deploy`

## Requirements traceability: autonomy model + four agents

| Requirement | Status | Where |
|---|---|---|
| AI never overrides security gates | ✅ | exit-code contract 0/2/1 *below* the LLM; `rules.py`, coherence + value checks override the model; re-gate after every fix |
| Informational → auto-document | ✅ | `gate/audit/*.jsonl`, `gate/metrics.csv`, escalation records |
| Low → apply approved fixes | ✅ | 5-field whitelist + `apt_upgrade`, confidence ≥70, single-shot |
| Medium → remediation PR | ✅ | `--proposal` + `input` approval (SoD), timeout fail-closed |
| High → block + notify | ✅ | fail-closed block + impact-framed escalation report (email needs SMTP) |
| Critical → block + escalate | ✅ | hard block + escalation record + archived evidence |
| Prod incident → predefined runbooks only | ⚠️ | drill + auto-rollback are bounded runbooks; scope is dev namespace only (no prod access by design) |
| Agent 1 Security Analyst | ⚠️ | Trivy findings + risk summary ✅; SAST/SCA param-gated (no SonarQube server yet); no duplicate correlation / explicit FP list |
| Agent 2 Remediation Engineer | ✅ | bounded patches + PR approval; never merges own fixes; **re-gate is the second pair of eyes** |
| Agent 3 Policy & Compliance | ✅ | deterministic gate + ISO/SOC 2 mapping + evidence collection; remediation status per-build (cross-build = `metrics.csv`) |
| Agent 4 SRE & Runtime Security | ✅ | drill failure analysis, authorized runbooks, availability measurement, scheduled drift detection; metrics correlation (Grafana) = roadmap |

**Known gaps (roadmap):** remediation PR against a real git remote (needs a git
server), Grafana metrics correlation, SonarQube/DefectDojo server wiring, Slack/
PagerDuty notification channels, least-privilege drill ServiceAccount,
cross-build escalation-outcome feedback log. Full research basis:
`../research-ai-devsecops.md`.

## Toolchain (matches the real estate)

Harbor · SonarQube · OWASP Dependency-Check · DefectDojo · RKE2/Helm/kubectl · Grafana
