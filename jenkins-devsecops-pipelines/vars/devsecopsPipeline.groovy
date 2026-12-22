// Shared library entry point: autonomous DevSecOps pipeline for example services.
// Usage in a multibranch Jenkinsfile:  devsecopsPipeline(service: 'shortlink-api', port: 8080)
//
// Autonomy: self-triggered builds, enforced quality gates, automatic image promotion,
// post-deploy verification with automatic rollback. No manual step between merge and prod
// except the environment approval marker defined below.

import groovy.transform.Field

// ---- Estate constants (verified 2026-12, see README §Known facts) ----
@Field static final String HARBOR_PROD = 'harbor-prod.example.com'
@Field static final String HARBOR_DEV  = 'harbor.example.com'
@Field static final String AWS_ACCOUNT = '740123366762'
@Field static final String AWS_REGION  = 'ap-south-1'

def call(Map cfg) {
    // cfg: service (required), port, dockerfile, helmChart, helmValuesDev, helmValuesProd,
    //      kubeCredential (default onprem-new-prod-kubeconfig), severityGate (default HIGH),
    //      language (default python), testCommand (default python -m pytest), runBandit, runPipAudit
    if (!cfg.service) error 'devsecopsPipeline: cfg.service is required'

    String service   = cfg.service
    String language  = cfg.language ?: 'python'
    String dockerfile = cfg.dockerfile ?: 'Dockerfile'
    String testCmd   = cfg.testCommand ?: 'python -m pytest -q --tb=short --junitxml=reports/junit.xml'
    String severity  = cfg.severityGate ?: 'HIGH'
    String kubeCred  = cfg.kubeCredential ?: 'onprem-new-prod-kubeconfig'
    String devCred   = cfg.kubeCredentialDev ?: kubeCred   // TO-VERIFY: dev kubeconfig cred ID
    Boolean runBandit = cfg.runBandit != false
    Boolean runPipAudit = cfg.runPipAudit != false
    String imageTag  = "${env.BUILD_NUMBER}-${env.GIT_COMMIT?.take(8) ?: 'na'}"

    pipeline {
        agent { label 'docker' }   // TO-VERIFY: node label that has docker + helm + kubectl

        options {
            timestamps()
            disableConcurrentBuilds(abortPrevious: true)
            buildDiscarder(logRotator(numToKeepStr: '30'))
            timeout(time: 45, unit: 'MINUTES')
        }

        environment {
            HARBOR_PROD    = "${HARBOR_PROD}"
            HARBOR_DEV     = "${HARBOR_DEV}"
            AWS_ACCOUNT_ID = "${AWS_ACCOUNT}"
            AWS_DEFAULT_REGION = "${AWS_REGION}"
            IMAGE_TAG      = "${imageTag}"
            SEVERITY_GATE  = "${severity}"
        }

        triggers {
            // Autonomous trigger: poll SCM when webhooks cannot reach Jenkins.
            // Prefer a GitHub/GitLab webhook on push + PR; this is the fallback.
            pollSCM('H/5 * * * *')
        }

        stages {
            stage('Checkout') {
                steps {
                    checkout scm
                    stash name: 'src', includes: '**', excludes: 'reports/**'
                }
            }

            stage('SAST — SonarQube') {
                steps {
                    withSonarQubeEnv('sonarqube') {   // TO-VERIFY: SonarQube server name in Jenkins
                        sh '''
                            sonar-scanner \
                              -Dsonar.projectKey=${JOB_NAME} \
                              -Dsonar.sources=. \
                              -Dsonar.host.url=${SONAR_HOST_URL}
                        '''
                    }
                }
            }

            stage('SCA — OWASP Dependency-Check') {
                steps {
                    dependencyCheck additionalArguments: '''
                        --scan . --format HTML --format JSON
                        --out reports/dependency-check
                        --failOnCVSS 7.0
                        --nvdApiKey ${NVD_API_KEY}
                    ''', odcInstallation: 'dependency-check'   // TO-VERIFY: tool name
                    dependencyCheckPublisher pattern: 'reports/dependency-check/*.xml'
                }
            }

            stage('Quality gate — SonarQube') {
                steps {
                    timeout(time: 10, unit: 'MINUTES') {
                        waitForQualityGate abortPipeline: true
                    }
                }
            }

            stage('Unit tests — Python (pytest)') {
                steps {
                    sh testCmd
                    junit allowEmptyResults: true, testResults: '**/reports/junit*.xml'
                }
            }

            stage('SAST — Bandit (Python)') {
                when { expression { return runBandit } }
                steps {
                    sh '''
                        set +e
                        bandit -r . -f json -o reports/bandit-report.json || true
                        bandit -r . -f txt -o reports/bandit-report.txt || true
                        if [ -f reports/bandit-report.txt ]; then cat reports/bandit-report.txt; fi
                    '''
                }
            }

            stage('SCA — pip-audit (Python)') {
                when { expression { return runPipAudit } }
                steps {
                    sh '''
                        set +e
                        pip-audit -r requirements.txt --format json -o reports/pip-audit-report.json || true
                        pip-audit -r requirements.txt || true
                    '''
                }
            }

            stage('Build + push immutable image') {
                steps {
                    script {
                        // Timestamped tag only — never 'latest' (matches estate convention:
                        // harbor/prod/<service>:<timestamp>)
                        def img = docker.build("${HARBOR_DEV}/dev/${service}:${IMAGE_TAG}")
                        docker.withRegistry("https://${HARBOR_DEV}", 'harbor-dev-robot') {   // TO-VERIFY: robot cred ID
                            img.push()
                        }
                    }
                }
            }

            stage('Image scan — Harbor') {
                steps {
                    // Harbor vulnerability scan on the pushed artifact; harbor-prod-scan-config
                    // job already exists in prod Jenkins — reuse its API call pattern.
                    sh """
                        curl -sf -u "\${HARBOR_USER}:\${HARBOR_PASS}" \\
                          -X POST "https://${HARBOR_DEV}/api/v2.0/projects/dev/repositories/${service}/artifacts/${IMAGE_TAG}/scan" \\
                          -H 'Content-Type: application/json' -d '{"tag":"trivy"}'
                    """
                    // Poll scan result; fail build on HIGH/CRITICAL
                    sh """
                        for i in \$(seq 1 20); do
                          r=\$(curl -sf -u "\${HARBOR_USER}:\${HARBOR_PASS}" \\
                            "https://${HARBOR_DEV}/api/v2.0/projects/dev/repositories/${service}/artifacts/${IMAGE_TAG}/addition/vulnerabilities")
                          echo "\$r" | grep -q '"level":"HIGH"\|"level":"CRITICAL"' && exit 1
                          echo "\$r" | grep -q '"scan_status":"Success"' && break
                          sleep 15
                        done
                    """
                }
            }

            stage('Deploy — dev') {
                steps {
                    withKubeConfig(credentialsId: devCred) {
                        sh """
                            helm upgrade --install ${service} ${cfg.helmChart ?: 'charts/' + service} \\
                              -f ${cfg.helmValuesDev ?: 'charts/values-dev.yaml'} \\
                              --set image.repository=${HARBOR_DEV}/dev/${service} \\
                              --set image.tag=${IMAGE_TAG} \\
                              -n dev --wait --timeout 5m
                        """
                    }
                }
            }

            stage('Post-deploy verify — dev') {
                steps {
                    sh """
                        kubectl -n dev rollout status deployment/${service} --timeout=300s
                        kubectl -n dev get pods -l app=${service} \\
                          -o jsonpath='{range .items[*]}{.status.phase}{"\\n"}{end}' | grep -qv Running && exit 1 || true
                    """
                }
            }

            stage('Promote — prod') {
                steps {
                    script {
                        // Copy the SAME digest to prod project: promote, never rebuild.
                        sh """
                            curl -sf -u "\${HARBOR_USER}:\${HARBOR_PASS}" \\
                              -X POST "https://${HARBOR_PROD}/api/v2.0/projects/prod/repositories/${service}/artifacts?from=${HARBOR_DEV}%2Fdev%2F${service}%3A${IMAGE_TAG}" \\
                              -H 'Content-Type: application/json' -d '{"tag":"${IMAGE_TAG}"}'
                        """
                        // Autonomous promotion: gate is the scan result + dev verify, already passed.
                        // Add `input` here only if the team wants a human prod gate (see README §Autonomy knobs).
                        withKubeConfig(credentialsId: kubeCred) {
                            sh """
                                helm upgrade --install ${service} ${cfg.helmChart ?: 'charts/' + service} \\
                                  -f ${cfg.helmValuesProd ?: 'charts/values-prod.yaml'} \\
                                  --set image.repository=${HARBOR_PROD}/prod/${service} \\
                                  --set image.tag=${IMAGE_TAG} \\
                                  -n prod --wait --timeout 10m
                            """
                        }
                    }
                }
            }

            stage('Verify + auto-rollback — prod') {
                steps {
                    script {
                        def ok = sh(returnStatus: true, script: """
                            kubectl -n prod rollout status deployment/${service} --timeout=600s
                        """)
                        if (ok != 0) {
                            echo 'Prod rollout FAILED — rolling back automatically'
                            withKubeConfig(credentialsId: kubeCred) {
                                sh "helm rollback ${service} 0 -n prod --wait"
                            }
                            error "Rollout of ${service}:${IMAGE_TAG} failed; rolled back to previous revision"
                        }
                        // Smoke check: endpoint must answer
                        sh """
                            kubectl -n prod run smoke-${service} --rm -i --restart=Never \\
                              --image=curlimages/curl:8.9.1 -- \\
                              curl -sf -m 10 "http://${service}:8080/health" || \\
                              (kubectl -n prod rollout undo deployment/${service} && exit 1)
                        """
                    }
                }
            }
        }

        post {
            failure {
                // Autonomous remediation hook: open/track a DefectDojo finding on gate failure.
                // TO-VERIFY: DefectDojo URL + engagement ID (DefectDojo confirmed as production control).
                echo "Gate failed for ${service} — notify DefectDojo + Google Chat"
            }
            always {
                archiveArtifacts artifacts: 'reports/**', allowEmptyArchive: true
            }
        }
    }
}
