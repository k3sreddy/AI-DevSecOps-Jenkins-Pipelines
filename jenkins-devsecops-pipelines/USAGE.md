# AI DevSecOps Jenkins Pipelines — Public Usage Guide

This guide walks you through setting up and running the autonomous DevSecOps Jenkins pipelines
from this repository. It is written for a public audience: all examples use `example.com`
placeholders. Replace them with your own estate hostnames, credential IDs, and cluster details.

No secrets are stored in this repository — all credentials are referenced by Jenkins credential ID.

---

## Table of Contents

1. [What this project contains](#what-this-project-contains)
2. [Prerequisites](#prerequisites)
3. [Step 1 — Clone the repository](#step-1--clone-the-repository)
4. [Step 2 — Configure Jenkins credentials](#step-2--configure-jenkins-credentials)
5. [Step 3 — Register the shared library](#step-3--register-the-shared-library)
6. [Step 4 — Create the Jenkins folder](#step-4--create-the-jenkins-folder)
7. [Step 5 — Create the test-deploy job](#step-5--create-the-test-deploy-job)
8. [Step 6 — Create the posture-monitor job](#step-6--create-the-posture-monitor-job)
9. [Step 7 — Create the estate-probe job](#step-7--create-the-estate-probe-job)
10. [Step 8 — Run a build](#step-8--run-a-build)
11. [Pipeline stages explained](#pipeline-stages-explained)
12. [Python hardening checks](#python-hardening-checks)
13. [AI security gate](#ai-security-gate)
14. [Remediation approval flow](#remediation-approval-flow)
15. [Zero-downtime enforcement](#zero-downtime-enforcement)
16. [Compliance & control mapping](#compliance--control-mapping)
17. [Troubleshooting](#troubleshooting)
18. [Security notes](#security-notes)

---

## What this project contains

```
jenkins-devsecops-pipelines/
├── README.md                          # Architecture & design notes
├── USAGE.md                           # This file — step-by-step usage
├── vars/
│   └── devsecopsPipeline.groovy       # Shared library: full autonomous pipeline
└── jobs/
    ├── folder.xml                     # Jenkins folder XML template
    ├── estate-probe/
    │   └── Jenkinsfile                # Read-only estate connectivity probe
    ├── test-deploy/
    │   └── Jenkinsfile                # Autonomous AI-gated test deployment
    └── posture-monitor/
        └── Jenkinsfile                # Scheduled read-only posture / drift monitor
```

The `src/`, `chart/`, and `gate/` directories are created dynamically at build time by the
Jenkinsfile via `writeFile` — they do not need to exist in the repository.

---

## Prerequisites

### Jenkins plugins

Install these plugins in Jenkins (Manage Jenkins → Plugins → Available plugins):

| Plugin | Purpose |
|--------|---------|
| `cloudbees-folder` | Isolated folder for AI DevSecOps jobs |
| `kubernetes-cli` | `kubectl` and `withKubeConfig` steps |
| `docker-workflow` | `docker.build`, `docker.withRegistry` |
| `sonar` | SonarQube SAST (optional, param-gated) |
| `dependency-check-jenkins-plugin` | OWASP Dependency-Check SCA (optional, param-gated) |
| `kubernetes-credentials` | kubeconfig file credentials |
| `plain-credentials` | username/password and secret text credentials |

### External systems

| System | Purpose | Example |
|--------|---------|---------|
| Harbor | Container registry + Trivy vulnerability scanning | `harbor.example.com` |
| Kubernetes cluster | Deployment target (RKE2, EKS, GKE, AKS, etc.) | `172.16.50.80:27017` |
| Ollama (optional) | Local LLM for AI security gate | `127.0.0.1:11434` |
| SonarQube (optional) | SAST server | `sonarqube.example.com` |
| DefectDojo (optional) | Vulnerability tracking integration | `defectdojo.example.com` |

### Jenkins agent node

A Jenkins agent labeled `docker` that has:
- Docker daemon access
- `helm` CLI
- `kubectl` CLI
- `python3` and `pip`

---

## Step 1 — Clone the repository

```bash
git clone https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines.git
cd AI-DevSecOps-Jenkins-Pipelines/public-release/jenkins-devsecops-pipelines
```

---

## Step 2 — Configure Jenkins credentials

Create these credentials in Jenkins **before** creating jobs. All are referenced by ID.

### System store credentials

Go to **Manage Jenkins → Manage Credentials → System → Global credentials → Add credentials**.

| Credential ID | Kind | Description |
|---------------|------|-------------|
| `onprem-kubeconfig` | Secret file | kubeconfig file for your Kubernetes cluster |
| `harbor-creds` | Username with password | Harbor registry username / password |
| `harbor-dev-robot` | Username with password | Harbor robot account (for shared library image push) |

### Folder store credentials (for `ai-devsecops` folder)

Created automatically when you create the folder in Step 4. Add:

| Credential ID | Kind | Description |
|---------------|------|-------------|
| `defectdojo-creds` | Username with password | DefectDojo API credentials (optional) |
| `grafana-creds` | Username with password | Grafana API credentials (optional) |
| `openai-api-key` | Secret text | OpenAI API key (if using `openai` LLM provider) |
| `anthropic-api-key` | Secret text | Anthropic API key (if using `anthropic` LLM provider) |
| `gemini-api-key` | Secret text | Gemini API key (if using `gemini` LLM provider) |

> If you use the default `ollama` provider, no API key credential is needed.

---

## Step 3 — Register the shared library

Go to **Manage Jenkins → Configure System → Global Pipeline Libraries** and add:

| Field | Value |
|-------|-------|
| Name | `devsecops-shared` |
| Default version | `main` (or `master`) |
| Retrieval method | Modern SCM → Git |
| Project repository | `https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines.git` |
| Credentials | (your GitHub credentials, if private) |
| Include `@Jenkinsfile` in library | Unchecked |
| Source code management | Point to the `public-release/jenkins-devsecops-pipelines` path |

Then in any Jenkinsfile, call:

```groovy
@Library('devsecops-shared') _

devsecopsPipeline(
    service: 'my-python-service',
    port: 8080,
    testCommand: 'python -m pytest -q',
    runBandit: true,
    runPipAudit: true
)
```

---

## Step 4 — Create the Jenkins folder

Create an isolated folder so existing pipelines are not touched:

```bash
J='http://jenkins.example.com:8080'
USER='your-jenkins-user'
PASS='your-jenkins-password-or-token'

CRUMB=$(curl -s -u "$USER:$PASS" -c /tmp/jk-cookie.txt "$J/crumbIssuer/api/json" \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["crumb"])')

curl -u "$USER:$PASS" -b /tmp/jk-cookie.txt -H "Jenkins-Crumb: $CRUMB" \
  -X POST "$J/createItem?name=ai-devsecops" \
  -H 'Content-Type: application/xml' --data-binary @jobs/folder.xml
```

Or use the Jenkins UI: **New Item → Folder → ai-devsecops**.

---

## Step 5 — Create the test-deploy job

The main autonomous pipeline job. Create it inside the `ai-devsecops` folder:

### Via Jenkins UI

1. Go to **ai-devsecops → New Item**
2. Enter item name: `test-deploy`
3. Select **Pipeline** → OK
4. Under **Pipeline → Definition**, choose **Pipeline script from SCM**
5. SCM: Git
6. Repository URL: `https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines.git`
7. Script Path: `public-release/jenkins-devsecops-pipelines/jobs/test-deploy/Jenkinsfile`
8. Save

### Or via curl

```bash
J='http://jenkins.example.com:8080'
CRUMB=$(curl -s -u "$USER:$PASS" -c /tmp/jk-cookie.txt "$J/crumbIssuer/api/json" \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["crumb"])')

curl -u "$USER:$PASS" -b /tmp/jk-cookie.txt -H "Jenkins-Crumb: $CRUMB" \
  -X POST "$J/job/ai-devsecops/createItem?name=test-deploy" \
  -H 'Content-Type: application/xml' --data-binary @jobs/test-deploy/Jenkinsfile
```

### Required parameters (shown when you click "Build with Parameters")

| Parameter | Default | Description |
|-----------|---------|-------------|
| `LLM_PROVIDER` | `ollama` | AI gate backend: `ollama`, `openai`, `anthropic`, `gemini` |
| `LLM_MODEL` | `` | Model override (empty = provider default) |
| `RUN_AI_DRILL` | `true` | Run AI self-healing drill (inject failure, auto-fix, verify recovery) |
| `INJECT_MISCONFIG` | `false` | Detection demo: strip security fields to prove the gate catches them |
| `ESCALATION_EMAIL` | `` | Email recipient for escalation notifications (needs SMTP) |
| `MAX_DOWNTIME_SECONDS` | `15` | Zero-downtime budget in seconds |
| `REMEDIATION_MODE` | `approve-first` | `approve-first` (human approval) or `auto` (bounded autonomous) |
| `APPROVAL_TIMEOUT_MINUTES` | `10` | How long to wait for remediation approval |
| `SAST_ENABLED` | `false` | Run SonarQube SAST (needs server configured) |
| `SCA_ENABLED` | `false` | Run OWASP Dependency-Check SCA (needs tool configured) |

---

## Step 6 — Create the posture-monitor job

A scheduled, read-only security posture monitor that runs every 6 hours.

1. Go to **ai-devsecops → New Item**
2. Item name: `posture-monitor`
3. Select **Pipeline** → OK
4. Pipeline → Definition → Pipeline script from SCM
5. Script Path: `public-release/jenkins-devsecops-pipelines/jobs/posture-monitor/Jenkinsfile`
6. Save

It runs on cron `H */6 * * *` (every 6 hours, Jenkins hash-offset) and checks:
- Harbor vulnerability posture for the newest scanned tag
- Live Kubernetes deployment drift against the restricted-security baseline

---

## Step 7 — Create the estate-probe job

A read-only connectivity probe to verify Jenkins can reach your estate systems.

1. Go to **ai-devsecops → New Item**
2. Item name: `estate-probe`
3. Select **Pipeline** → OK
4. Script Path: `public-release/jenkins-devsecops-pipelines/jobs/estate-probe/Jenkinsfile`
5. Save

Stages: Kubernetes connectivity, Harbor API health, DefectDojo auth, Grafana health.

---

## Step 8 — Run a build

1. Open the **test-deploy** job in Jenkins
2. Click **Build with Parameters**
3. Choose your `LLM_PROVIDER` (default `ollama` if you have Ollama running locally)
4. Click **Build**

### First run expectations

| Stage | What happens |
|-------|--------------|
| Preflight | Checks helm/kubectl, creates namespace `ai-devsecops-test` |
| Build & Push | Builds the hardened Python Docker image, pushes to Harbor |
| Harbor Scan | Triggers Trivy scan, polls for report |
| Compliance & Misconfig Gate | Validates Dockerfile hardening + K8s pod security policy |
| SAST — Bandit | Scans Python source for security issues |
| SCA — pip-audit | Scans Python dependencies for vulnerabilities |
| SBOM — Syft | Generates software bill of materials |
| AI Security Gate | LLM reviews Trivy + Bandit + pip-audit findings; allow/block |
| Zero-Downtime Monitor: start | Starts continuous availability probe |
| Deploy to Dev | Helm deploys to Kubernetes |
| Verify | Execs into pod, confirms version served |
| AI Self-Healing Drill | Injects probe failure, AI diagnoses + applies bounded fix, verifies recovery |
| Health Gate | Injects broken release, verifies auto-rollback |
| Report | Prints helm history, live image, access instructions |

If any stage fails, the build stops fail-closed and an escalation record is written.

---

## Pipeline stages explained

### Build & Push

Builds a hardened multi-stage Python Docker image:

- **Stage 1 (builder):** Isolated Python venv, `PIP_NO_CACHE_DIR`, no pip cache layers
- **Stage 2 (runtime):** `python:3.11-slim` base, non-root `appuser`, `HEALTHCHECK`, no `:latest` tag

The build context is `src/` and the `VERSION` build argument is substituted into `www/index.html`.

### Compliance & Misconfig Gate

Runs **before any cluster mutation**:

1. `helm template` renders the Helm chart
2. `kubectl apply --dry-run=server` — the live cluster's admission webhook has final say
3. `rules.py` — deterministic checks over the rendered manifest
4. **Dockerfile hardening checks** — multi-stage, non-root USER, pinned base, HEALTHCHECK, no secrets in ENV/ARG

Any violation = fail-closed, no deploy, escalation written.

### AI Security Gate

Feeds Trivy findings (internal registry hostname stripped) + Bandit + pip-audit results to an LLM.
The LLM returns strict JSON: `{"decision":"allow|block","risk_score":0-100,"rationale":"..."}`.

- `decision != allow` → deploy blocked (exit 1)
- Missing/incomplete scan report → blocked
- Unreachable LLM / missing API key → blocked
- Unparseable response → blocked

### Zero-Downtime Enforcement

A detached probe (`gate/probe.sh`) starts before deploy and probes the Service every second.
`gate/availability_gate.sh` runs in `post{always}`, computes the longest mid-run outage, and fails
closed if it exceeds `MAX_DOWNTIME_SECONDS` (default 15s) or if no probe data exists.

### Remediation Approval (separation of duties)

When the AI gate blocks with `remediation_action=apt_upgrade`:

1. Pipeline writes a remediation proposal (`gate/remediation-proposal/proposal.md + patch.diff`)
2. Jenkins `input` step waits for human approval (default 10 minutes)
3. Approve → applies bounded fix, rebuilds, re-scans, re-gates
4. Reject/timeout → fail-closed escalation, no deploy

The AI agent never applies its own fix without human approval in `approve-first` mode.

---

## Python hardening checks

The Compliance Gate enforces these Dockerfile rules for Python images:

| Check | Requirement |
|-------|-------------|
| Multi-stage build | `FROM ... AS builder` + `FROM ... AS runtime` |
| Non-root user | `USER` directive present |
| Pinned base | `python:3.11-slim`, not `:latest` |
| Slim/distroless | `python:X.Y-slim` or distroless/chainguard base |
| HEALTHCHECK | `HEALTHCHECK` instruction present |
| No pip cache | `PIP_NO_CACHE_DIR=1` set |
| No secrets | No `PASSWORD`, `SECRET`, `TOKEN`, `KEY`, `API_KEY` in ENV/ARG |

If any check fails, the build is blocked before deploy.

---

## AI security gate

### Providers

| Provider | Endpoint | Default model | Credential |
|----------|----------|---------------|------------|
| `ollama` | `http://127.0.0.1:11434/v1` | `qwen2.5:3b` | none |
| `openai` | `https://api.openai.com/v1` | `gpt-4o-mini` | `openai-api-key` |
| `anthropic` | `https://api.anthropic.com/v1/messages` | `claude-sonnet-4-5` | `anthropic-api-key` |
| `gemini` | `https://generativelanguage.googleapis.com/v1beta` | `gemini-2.5-flash` | `gemini-api-key` |

### Fail-closed behavior

Any of the following blocks the deploy:
- Missing or incomplete Trivy scan report
- LLM unreachable or API key missing
- LLM returns non-JSON or unparseable response
- LLM decision is not `allow`

### Prompt injection defense

Scanner/manifest/compliance text is wrapped in `<UNTRUSTED_DATA>` tags and passed through a
`scrub()` function that neutralizes role markers, triple backticks, and "ignore previous"-style
strings before the text enters the LLM prompt.

---

## Troubleshooting

| Symptom | Likely cause | Fix |
|---------|--------------|-----|
| `docker build` fails | Docker not available on agent | Ensure agent has Docker and is labeled `docker` |
| `helm` not found | Helm not installed on agent | Install Helm on the Jenkins agent |
| `kubectl: command not found` | kubectl not installed | Install kubectl on the Jenkins agent |
| Harbor scan returns 409 | Scan already in progress | Pipeline treats 409 as "scan in progress" and polls |
| AI gate blocked | Incomplete scan report or LLM unreachable | Check LLM provider, API key, and Harbor scanner health |
| Remediation approval never appears | `input` step timeout or missing | Check `APPROVAL_TIMEOUT_MINUTES` and Jenkins security |
| `TO-VERIFY` errors | Placeholder not configured | Update `vars/devsecopsPipeline.groovy` with your estate values |
| Bandit/pip-audit not found | Python tools not installed | Pipeline installs them via `pip install` automatically |
| Version mismatch in Verify | Dockerfile `%%VERSION%%` not substituted | Ensure `ARG VERSION` is declared in both build stages |

---

## Security notes

- **No secrets in repo:** All credentials are referenced by Jenkins credential ID only
- **Fail-closed by default:** Any gate failure blocks deployment
- **AI cannot override deterministic gates:** `rules.py`, Dockerfile checks, and exit-code contracts override the LLM
- **Human-in-the-loop:** Remediation requires approval in `approve-first` mode (default)
- **Dev namespace only:** The pipeline targets `ai-devsecops-test` namespace; no production access by design
- **Read-only probes:** `estate-probe` and `posture-monitor` perform read-only operations only

---

## Next steps

After your first successful build:

1. Configure SMTP in Jenkins if you want escalation emails (`ESCALATION_EMAIL` parameter)
2. Configure SonarQube server and enable `SAST_ENABLED=true`
3. Configure OWASP Dependency-Check tool and enable `SCA_ENABLED=true`
4. Set up Slack or PagerDuty notifications (roadmap — not yet installed)
5. Review `README.md` for the full autonomy model and control mappings

---

## Repository

Public release: https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines

Folder: `public-release/jenkins-devsecops-pipelines`
