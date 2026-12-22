# Cloud Deployment Guide: AWS, GCP, OpenStack

This guide explains how to adapt the AI DevSecOps Jenkins pipelines for
Amazon Web Services (AWS), Google Cloud Platform (GCP), and OpenStack.

The pipeline core (`kubectl`, `helm`, `rollout status`, AI security gate,
compliance gate, zero-downtime probe) is cloud-agnostic. What changes per
cloud is the **container registry**, **Kubernetes cluster type**, and **authentication
mechanism**.

---

## Architecture Overview

| Component | On-Prem / ICS (default) | AWS | GCP | OpenStack |
|-----------|------------------------|-----|-----|-----------|
| Container Registry | Harbor (`harbor.example.com`) | Amazon ECR | Google Artifact Registry | Self-hosted Harbor on VM |
| Kubernetes | RKE2 / bare metal | Amazon EKS | Google Kubernetes Engine | OpenStack Magnum / self-managed |
| Auth | kubeconfig file + static creds | IAM Role / IRSA | Workload Identity | Keystone / application credentials |
| Jenkins Agent | VM with `docker` label | EC2 / EKS node | GCE / GKE node | OpenStack VM / bare metal |
| Image Scanning | Trivy via Harbor | ECR Scan + Trivy | Artifact Registry + Trivy | Trivy via self-hosted registry |
| Load Balancer | MetalLB / NGINX | NLB / ALB | Cloud Load Balancing | Octavia (LBaaS) |

---

## Prerequisites (all clouds)

### Jenkins plugins

| Plugin | Purpose |
|--------|---------|
| `cloudbees-folder` | Isolated folder for AI DevSecOps jobs |
| `kubernetes-cli` | `kubectl`, `withKubeConfig` |
| `docker-workflow` | `docker.build`, `docker.withRegistry` |
| `plain-credentials` | username/password, secret text credentials |
| `kubernetes-credentials` | kubeconfig file credentials |
| `aws-steps` (optional) | AWS SDK steps for Jenkins pipelines |
| `google-oauth-plugin` (optional) | GCP OAuth integration |

### Jenkins agent requirements

The agent labeled `docker` must have:
- Docker daemon (or Docker socket mounted)
- `helm` CLI
- `kubectl` CLI
- `python3` + `pip`
- Cloud CLI (`aws` / `gcloud` / `openstack`) depending on target cloud

---

## AWS (Amazon EKS + Amazon ECR)

### 1. Create ECR repository

```bash
aws ecr create-repository \
  --repository-name ai-devsecops-testapp \
  --region ap-south-1
```

### 2. Create EKS cluster

```bash
eksctl create cluster \
  --name ai-devsecops \
  --region ap-south-1 \
  --nodes 2 \
  --nodegroup-name standard-workers \
  --node-type t3.medium

# Generate kubeconfig
aws eks update-kubeconfig --region ap-south-1 --name ai-devsecops
```

### 3. Jenkins credentials

| Credential ID | Kind | Value |
|---------------|------|-------|
| `harbor-creds` | Username with password | Username: `AWS`, Password: ECR auth token (`aws ecr get-login-password`) |
| `onprem-kubeconfig` | Secret file | EKS kubeconfig (`~/.kube/config`) |
| `aws-creds` | Username with password | AWS Access Key ID / Secret Access Key |

### 4. AWS-specific Jenkinsfile

Located at `clouds/aws/Jenkinsfile`. Key differences from the base pipeline:

- Uses `aws ecr get-login-password` for registry authentication
- Builds and pushes to `<account-id>.dkr.ecr.<region>.amazonaws.com`
- EKS kubeconfig for cluster access
- IAM Roles for Service Accounts (IRSA) recommended for pod-level AWS access

### 5. AWS Helm values (`clouds/aws/values-eks.yaml`)

```yaml
image:
  repository: <account-id>.dkr.ecr.ap-south-1.amazonaws.com/ai-devsecops-testapp
  tag: latest
replicas: 2
service:
  type: LoadBalancer
resources:
  limits:
    cpu: 200m
    memory: 128Mi
  requests:
    cpu: 50m
    memory: 64Mi
autoscaling:
  enabled: true
  minReplicas: 2
  maxReplicas: 10
  targetCPUUtilizationPercentage: 70
```

---

## GCP (Google Kubernetes Engine + Artifact Registry)

### 1. Create Artifact Registry repository

```bash
gcloud artifacts repositories create ai-devsecops \
  --repository-format=docker \
  --location=us-central1 \
  --description="AI DevSecOps container images"

# Configure Docker authentication
gcloud auth configure-docker us-central1-docker.pkg.dev
```

### 2. Create GKE cluster

```bash
gcloud container clusters create ai-devsecops \
  --region=us-central1 \
  --num-nodes=2 \
  --machine-type=e2-medium

# Generate kubeconfig
gcloud container clusters get-credentials ai-devsecops \
  --region=us-central1 \
  --project=<your-project-id>
```

### 3. Jenkins credentials

| Credential ID | Kind | Value |
|---------------|------|-------|
| `harbor-creds` | Username with password | Username: `_json_key`, Password: GCP service account JSON key |
| `onprem-kubeconfig` | Secret file | GKE kubeconfig (`~/.kube/config`) |
| `gcp-sa-key` | Secret text | GCP service account JSON key (for `gcloud` auth) |

### 4. GCP-specific Jenkinsfile

Located at `clouds/gcp/Jenkinsfile`. Key differences:

- Uses `gcloud auth activate-service-account` + `gcloud auth configure-docker`
- Builds and pushes to `us-central1-docker.pkg.dev/<project>/ai-devsecops/`
- GKE kubeconfig for cluster access
- Workload Identity recommended for pod-level GCP access

### 5. GCP Helm values (`clouds/gcp/values-gke.yaml`)

```yaml
image:
  repository: us-central1-docker.pkg.dev/<project-id>/ai-devsecops/ai-devsecops-testapp
  tag: latest
replicas: 2
service:
  type: LoadBalancer
resources:
  limits:
    cpu: 200m
    memory: 128Mi
  requests:
    cpu: 50m
    memory: 64Mi
autoscaling:
  enabled: true
  minReplicas: 2
  maxReplicas: 10
  targetCPUUtilizationPercentage: 70
```

---

## OpenStack (Magnum + Self-hosted Registry)

### 1. Deploy Harbor on OpenStack VM

OpenStack does not provide a managed container registry. Deploy Harbor on a VM:

```bash
# Launch a VM for Harbor
openstack server create --flavor m1.medium --image ubuntu-22.04 \
  --network private-net --security-group harbor-sg harbor-vm

# Install Harbor on the VM (docker-compose based)
# Configure Jenkins to point to https://<harbor-vm-ip>
```

Or use an external Harbor instance and point Jenkins to it.

### 2. Create Kubernetes cluster via Magnum

```bash
# Create cluster template
openstack coe cluster template create k8s-template \
  --image fedora-coreos \
  --flavor m1.medium \
  --keypair my-key \
  --external-network public-net \
  --dns-nameserver 8.8.8.8 \
  --network-driver calico \
  --coe kubernetes

# Create cluster
openstack coe cluster create ai-devsecops \
  --cluster-template k8s-template \
  --node-count 2 \
  --master-count 1

# Get kubeconfig
openstack coe cluster config ai-devsecops --dir /tmp/kubeconfig
```

### 3. Jenkins credentials

| Credential ID | Kind | Value |
|---------------|------|-------|
| `harbor-creds` | Username with password | Harbor username / password |
| `onprem-kubeconfig` | Secret file | Magnum cluster kubeconfig |
| `openstack-creds` | Username with password | OpenStack username / password / project |

### 4. OpenStack-specific Jenkinsfile

Located at `clouds/openstack/Jenkinsfile`. Key differences:

- Sources OpenStack RC file or uses `clouds.yaml` for auth
- Uses `openstack coe cluster config` to retrieve kubeconfig
- Harbor running on OpenStack VM as container registry
- Cinder for persistent volumes, Octavia for load balancing

### 5. OpenStack Helm values (`clouds/openstack/values-magnum.yaml`)

```yaml
image:
  repository: <harbor-vm-ip>/ai-devsecops/ai-devsecops-testapp
  tag: latest
replicas: 2
service:
  type: LoadBalancer
  annotations:
    service.beta.kubernetes.io/openstack-internal-load-balancer: "true"
resources:
  limits:
    cpu: 200m
    memory: 128Mi
  requests:
    cpu: 50m
    memory: 64Mi
```

---

## Cloud-Specific Jenkinsfile Variants

Each cloud variant under `clouds/<provider>/` contains:

| File | Purpose |
|------|---------|
| `Jenkinsfile` | Cloud-adapted pipeline (registry login, kubeconfig, cloud CLI) |
| `values-<cloud>.yaml` | Helm values tuned for that cloud's load balancer and node types |

### How to use a cloud variant

```bash
# Example: deploy to AWS EKS
cp clouds/aws/Jenkinsfile jobs/test-deploy/Jenkinsfile
cp clouds/aws/values-eks.yaml chart/values.yaml

# Update IMG_REPO in Jenkinsfile to your ECR URI
# Create Jenkins credentials per the table above
# Run the build
```

Or create a separate Jenkins job per cloud, each pointing at its respective Jenkinsfile.

---

## Cloud Credential Mapping Table

| Cloud | Registry Cred ID | Kubeconfig Cred ID | Cloud Auth Cred ID | Registry URL Example |
|-------|-----------------|-------------------|-------------------|---------------------|
| AWS | `harbor-creds` | `onprem-kubeconfig` | `aws-creds` | `123456789012.dkr.ecr.ap-south-1.amazonaws.com` |
| GCP | `harbor-creds` | `onprem-kubeconfig` | `gcp-sa-key` | `us-central1-docker.pkg.dev/my-project/ai-devsecops` |
| OpenStack | `harbor-creds` | `onprem-kubeconfig` | `openstack-creds` | `<harbor-vm-ip>/ai-devsecops` |
| On-prem | `harbor-creds` | `onprem-kubeconfig` | (none) | `harbor.example.com` |

---

## Cloud-Specific Security Hardening

### AWS
- **IRSA** (IAM Roles for Service Accounts): pods get temporary AWS credentials via OIDC, no static keys in K8s secrets
- **ECR image scanning**: enable scan on push; use Trivy for deeper vulnerability scans
- **AWS Secrets Manager / Parameter Store**: store DB passwords and API keys outside K8s
- **EKS Pod Identity**: alternative to IRSA for fine-grained pod permissions
- **Security Groups**: restrict pod-to-pod and pod-to-external traffic via VPC CNI

### GCP
- **Workload Identity**: GKE pods authenticate to GCP services via workload identity pool
- **Binary Authorization**: enforce that only signed images can deploy
- **Secret Manager**: store sensitive config outside K8s secrets
- **GKE Audit Logging + Security Command Center**: monitor cluster activity

### OpenStack
- **Keystone**: service-to-service authentication
- **Barbican**: OpenStack secret management (key management service)
- **Magnum TLS**: TLS-enabled etcd for the Kubernetes cluster
- **Neutron security groups**: restrict network traffic at the port level

---

## Network & Load Balancing per Cloud

| Cloud | Load Balancer | Ingress Controller | Network Policy |
|-------|--------------|-------------------|----------------|
| AWS | NLB / ALB | AWS Load Balancer Controller | Calico / Cilium / AWS VPC CNI |
| GCP | Cloud Load Balancing | GKE Ingress | Calico / Cilium / GKE Dataplane V2 |
| OpenStack | Octavia (LBaaS) | NGINX / Traefik | Calico / Open vSwitch |
| On-prem | MetalLB / NGINX | NGINX Ingress | Calico / Cilium |

The base `chart/templates/service.yaml` creates a `ClusterIP` service. For cloud, change to `LoadBalancer` or add an Ingress:

```yaml
apiVersion: v1
kind: Service
metadata:
  name: {{ .Release.Name }}
spec:
  type: LoadBalancer
  selector:
    app: {{ .Release.Name }}
  ports:
    - port: 80
      targetPort: 8080
```

---

## Multi-Cloud Directory Structure

```
jenkins-devsecops-pipelines/
├── README.md
├── USAGE.md
├── CLOUD_DEPLOYMENT.md       # this file
├── vars/
│   └── devsecopsPipeline.groovy
├── jobs/
│   ├── folder.xml
│   ├── estate-probe/Jenkinsfile
│   ├── test-deploy/Jenkinsfile     # base (on-prem)
│   └── posture-monitor/Jenkinsfile
├── clouds/
│   ├── aws/
│   │   ├── Jenkinsfile       # AWS EKS + ECR variant
│   │   └── values-eks.yaml   # Helm values for EKS
│   ├── gcp/
│   │   ├── Jenkinsfile       # GCP GKE + Artifact Registry variant
│   │   └── values-gke.yaml   # Helm values for GKE
│   └── openstack/
│       ├── Jenkinsfile       # OpenStack Magnum + Harbor variant
│       └── values-magnum.yaml # Helm values for Magnum
```

---

## Quick Start: AWS EKS

```bash
# 1. Clone repo
git clone https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines.git
cd AI-DevSecOps-Jenkins-Pipelines/public-release/jenkins-devsecops-pipelines

# 2. Create ECR repository
aws ecr create-repository --repository-name ai-devsecops-testapp --region ap-south-1

# 3. Create EKS cluster
eksctl create cluster --name ai-devsecops --region ap-south-1 --nodes 2

# 4. Get kubeconfig (save as Jenkins credential: onprem-kubeconfig)
aws eks update-kubeconfig --region ap-south-1 --name ai-devsecops

# 5. Get ECR auth token (save as Jenkins credential: harbor-creds)
# Username: AWS, Password: <aws ecr get-login-password output>

# 6. Copy AWS variant into jobs
cp clouds/aws/Jenkinsfile jobs/test-deploy/Jenkinsfile
cp clouds/aws/values-eks.yaml chart/values.yaml

# 7. Update IMG_REPO in Jenkinsfile to your ECR URI
# 8. Create Jenkins folder + jobs (see USAGE.md Step 4-7)
# 9. Run build
```

---

## Quick Start: GCP GKE

```bash
# 1. Clone repo
git clone https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines.git
cd AI-DevSecOps-Jenkins-Pipelines/public-release/jenkins-devsecops-pipelines

# 2. Create Artifact Registry repo
gcloud artifacts repositories create ai-devsecops \
  --repository-format=docker \
  --location=us-central1

# 3. Create GKE cluster
gcloud container clusters create ai-devsecops \
  --region=us-central1 --num-nodes=2

# 4. Get kubeconfig (save as Jenkins credential: onprem-kubeconfig)
gcloud container clusters get-credentials ai-devsecops \
  --region=us-central1 --project=<project-id>

# 5. Create GCP service account key (save as Jenkins credential: gcp-sa-key)
gcloud iam service-accounts keys create key.json \
  --iam-account=sa@project.iam.gserviceaccount.com

# 6. Copy GCP variant into jobs
cp clouds/gcp/Jenkinsfile jobs/test-deploy/Jenkinsfile
cp clouds/gcp/values-gke.yaml chart/values.yaml

# 7. Update IMG_REPO in Jenkinsfile to your Artifact Registry URI
# 8. Create Jenkins folder + jobs (see USAGE.md Step 4-7)
# 9. Run build
```

---

## Quick Start: OpenStack Magnum

```bash
# 1. Clone repo
git clone https://github.com/k3sreddy/AI-DevSecOps-Jenkins-Pipelines.git
cd AI-DevSecOps-Jenkins-Pipelines/public-release/jenkins-devsecops-pipelines

# 2. Deploy Harbor on an OpenStack VM (or use existing Harbor)

# 3. Create Magnum cluster
openstack coe cluster create ai-devsecops \
  --cluster-template k8s-template --node-count 2 --master-count 1

# 4. Get kubeconfig (save as Jenkins credential: onprem-kubeconfig)
openstack coe cluster config ai-devsecops --dir /tmp/kubeconfig

# 5. Copy OpenStack variant into jobs
cp clouds/openstack/Jenkinsfile jobs/test-deploy/Jenkinsfile
cp clouds/openstack/values-magnum.yaml chart/values.yaml

# 6. Update IMG_REPO and HARBOR in Jenkinsfile to your Harbor endpoint
# 7. Create Jenkins folder + jobs (see USAGE.md Step 4-7)
# 8. Run build
```

---

## What to Customize per Cloud

| Item | AWS | GCP | OpenStack |
|------|-----|-----|-----------|
| `IMG_REPO` | ECR URI | Artifact Registry URI | Harbor VM IP/hostname |
| Registry login command | `aws ecr get-login-passeword` | `gcloud auth configure-docker` | `docker login` to Harbor |
| kubeconfig source | `aws eks update-kubeconfig` | `gcloud container clusters get-credentials` | `openstack coe cluster config` |
| Cloud CLI on agent | `aws` | `gcloud` | `openstack` |
| Load balancer type | NLB / ALB | Cloud LB | Octavia |
| Cloud auth in pods | IRSA | Workload Identity | Keystone / app credentials |

---

## Known Limitations

- The test application is a minimal Python HTTP server (smoke test), not a production microservice
- SonarQube and OWASP Dependency-Check are param-gated and require server configuration
- Slack/PagerDuty notifications are not yet installed
- Prod access is out of scope by design (dev namespace only)
- Each cloud variant requires its own Jenkins job or parameterized `CLOUD_PROVIDER` choice

---

## Next Steps

1. Choose your target cloud and copy the corresponding `clouds/<provider>/Jenkinsfile` into `jobs/test-deploy/Jenkinsfile`
2. Copy the corresponding `values-<cloud>.yaml` into `chart/values.yaml`
3. Create Jenkins credentials per the credential mapping table
4. Update `IMG_REPO` and `HARBOR` in the Jenkinsfile to your cloud's registry URI
5. Create the Jenkins folder and jobs per `USAGE.md` Steps 4-7
6. Run a build and verify the AI security gate, compliance gate, and zero-downtime enforcement work
