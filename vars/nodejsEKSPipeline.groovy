
def call(Map configMap) {
    pipeline {
        agent {
            node {
                label 'ROBOSHOP'
            }
        }

        environment {
            acc_id = "722741356463"
            project = configMap.get("project")
            component = configMap.get("component")
            org = "mostandmore4u"
        }

        options {
            disableConcurrentBuilds()
            timeout(time: 15, unit: 'MINUTES')
        }

        stages {

            // ==========================================
            // READ APPLICATION VERSION
            // ==========================================

            stage('Read version') {
                steps {
                    script {
                        def packageJson = readJSON file: 'package.json'

                        // Extract the version property
                        env.appVersion = packageJson.version

                        echo "The application version is: ${env.appVersion}"
                    }
                }
            }

            // ==========================================
            // INSTALL DEPENDENCIES
            // ==========================================

            stage('Install Dependencies') {
                steps {
                    script {

                        // CHANGE 1:
                        // Use npm ci when package-lock.json exists.
                        // This ensures reproducible dependency installation.
                        // Retain npm install for existing components
                        // that do not have a committed lockfile.

                        sh '''
                            set -e

                            if [ -f package-lock.json ]; then
                                echo "Lockfile found. Running npm ci"
                                npm ci
                            else
                                echo "Lockfile not found. Running npm install"
                                npm install
                            fi
                        '''
                    }
                }
            }

            // ==========================================
            // UNIT TESTS
            // ==========================================

            // This command generates coverage and test reports.
            // SonarQube can use these reports for quality analysis.

            stage('Unit tests') {
                steps {
                    script {
                        try {
                            sh """
                                npm test
                            """

                            utils.updateCommitStatus(
                                "success",
                                "unit tests are successful",
                                "unit-tests"
                            )
                        }
                        catch (Exception e) {

                            // CHANGE 2:
                            // Corrected "failiure" to "failure".

                            utils.updateCommitStatus(
                                "failure",
                                "unit tests are failed",
                                "unit-tests"
                            )

                            // CHANGE 3:
                            // Stop the pipeline when unit tests fail.

                            throw e
                        }
                    }
                }
            }

            // ==========================================
            // SONARQUBE ANALYSIS
            // ==========================================

            stage('SonarQube Analysis') {
                steps {

                    // Original SonarQube configuration retained.
                    // 'sonar-server' must match Jenkins configuration.

                    /*
                    script {
                        def scannerHome = tool 'sonar-8'

                        echo "Scanner home: ${scannerHome}"

                        withSonarQubeEnv('sonar-server') {
                            sh "${scannerHome}/bin/sonar-scanner"
                        }
                    }
                    */

                    // Existing dummy SonarQube stage retained.

                    script {
                        sh """
                            echo "sonarqube analysis done"
                        """
                    }
                }
            }

            // ==========================================
            // SONARQUBE QUALITY GATE
            // ==========================================

            stage('SonarQube Quality Gate') {
                steps {
                    timeout(time: 10, unit: 'MINUTES') {
                        script {

                            // Original dummy quality gate retained.
                            // def qg = waitForQualityGate()

                            def qg = "OK"

                            // if (qg.status != 'OK')

                            if (qg != 'OK') {
                                utils.updateCommitStatus(
                                    "failure",
                                    "sonar scan are failed",
                                    "sonar-scan"
                                )

                                error "Pipeline aborted: ${qg}"
                            }
                            else {
                                utils.updateCommitStatus(
                                    "success",
                                    "sonar scan are successful",
                                    "sonar-scan"
                                )
                            }
                        }
                    }
                }
            }

            // ==========================================
            // DEPENDENCY SECURITY CHECK
            // ==========================================

            stage('Check Dependabot Alerts') {
                steps {
                    script {
                        try {

                            // CHANGE 4:
                            // Identify the current Jenkins multibranch
                            // pipeline branch.

                            def currentBranch = env.BRANCH_NAME

                            if (!currentBranch?.trim()) {
                                error "Unable to determine current Git branch"
                            }

                            echo "Current Git branch: ${currentBranch}"

                            // CHANGE 5:
                            // Run npm audit on the dependencies of
                            // the currently checked-out branch.
                            //
                            // Applies to ALL branches.
                            // Fail on HIGH or CRITICAL vulnerabilities.
                            // Moderate and low findings remain visible.

                            sh '''
                                set -e

                                echo "================================"
                                echo "Current Branch Dependency Scan"
                                echo "================================"

                                npm audit --audit-level=high
                            '''

                            // CHANGE 6:
                            // GitHub Dependabot alerts refer to the
                            // repository's default branch.
                            //
                            // Run the additional Dependabot API check
                            // only when building the main branch.
                            //
                            // Feature branches are still protected
                            // by the npm audit security gate above.

                            if (currentBranch == 'main') {

                                echo "Main branch detected"
                                echo "Running additional Dependabot check"

                                withCredentials([
                                    string(
                                        credentialsId: 'github-token',
                                        variable: 'GH_TOKEN'
                                    )
                                ]) {

                                    sh '''
                                        set -eu

                                        REPO="${org}/${component}"

                                        # CHANGE 7:
                                        # Validate API responses and check
                                        # every page of high/critical alerts.

                                        ALERTS_FILE=$(mktemp)

                                        trap 'rm -f "$ALERTS_FILE"' EXIT

                                        PAGE=1
                                        HIGH_CRITICAL_COUNT=0

                                        echo "---- Open Dependabot Alerts ----"

                                        while true; do

                                            curl -fsSL \
                                                -H "Accept: application/vnd.github+json" \
                                                -H "Authorization: Bearer ${GH_TOKEN}" \
                                                -H "X-GitHub-Api-Version: 2026-03-10" \
                                                "https://api.github.com/repos/${REPO}/dependabot/alerts?state=open&severity=high,critical&per_page=100&page=${PAGE}" \
                                                -o "$ALERTS_FILE"

                                            jq -e 'type == "array"' \
                                                "$ALERTS_FILE" > /dev/null

                                            jq -r '.[] | [.number, .security_vulnerability.severity, .dependency.package.name, .security_advisory.ghsa_id] | @tsv' \
                                                "$ALERTS_FILE"

                                            PAGE_COUNT=$(jq 'length' "$ALERTS_FILE")

                                            HIGH_CRITICAL_COUNT=$((HIGH_CRITICAL_COUNT + PAGE_COUNT))

                                            if [ "$PAGE_COUNT" -lt 100 ]; then
                                                break
                                            fi

                                            PAGE=$((PAGE + 1))

                                        done

                                        echo "High/Critical alert count: ${HIGH_CRITICAL_COUNT}"

                                        if [ "$HIGH_CRITICAL_COUNT" -gt 0 ]; then

                                            echo "Found HIGH/CRITICAL dependency alerts."
                                            echo "Failing pipeline."

                                            exit 1

                                        else

                                            echo "No HIGH/CRITICAL Dependabot alerts found."

                                        fi
                                    '''
                                }
                            }
                            else {

                                // Feature branches use the current
                                // branch npm audit result instead of
                                // unrelated default branch alerts.

                                echo "Non-main branch: ${currentBranch}"
                                echo "Current branch npm audit passed."
                                echo "Default branch Dependabot check is not applicable."
                            }

                            // Existing GitHub commit status retained.

                            utils.updateCommitStatus(
                                "success",
                                "library scan success",
                                "library-scan"
                            )
                        }
                        catch (Exception e) {

                            utils.updateCommitStatus(
                                "failure",
                                "library scan failed",
                                "library-scan"
                            )

                            throw e
                        }
                    }
                }
            }

            // ==========================================
            // DOCKER BUILD
            // ORIGINAL FUNCTIONALITY RETAINED
            // ==========================================

            stage('Docker Build') {
                steps {
                    script {

                        // AWS authentication

                        try {
                            withAWS(
                                credentials: 'aws-creds',
                                region: 'us-east-1'
                            ) {
                                sh """
                                    aws ecr get-login-password --region us-east-1 | docker login --username AWS --password-stdin ${acc_id}.dkr.ecr.us-east-1.amazonaws.com

                                    docker build -t ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${env.appVersion} .
                                """
                            }

                            utils.updateCommitStatus(
                                "success",
                                "image build successful",
                                "build-image"
                            )
                        }
                        catch (Exception e) {

                            utils.updateCommitStatus(
                                "failure",
                                "image build failed",
                                "build-image"
                            )

                            throw e
                        }
                    }
                }
            }

            // ==========================================
            // TRIVY SECURITY SCAN
            // ORIGINAL FUNCTIONALITY RETAINED
            // ==========================================

            stage('Trivy Scan') {
                steps {
                    script {

                        def dockerfileScan = sh(
                            script: """
                                trivy config --exit-code 1 --severity HIGH,CRITICAL --format table ./Dockerfile
                            """,
                            returnStatus: true
                        )

                        def imageScan = sh(
                            script: """
                                trivy image --scanners vuln --pkg-types os --exit-code 1 --severity HIGH,CRITICAL --format table ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${appVersion}
                            """,
                            returnStatus: true
                        )

                        if (dockerfileScan != 0 || imageScan != 0) {

                            utils.updateCommitStatus(
                                "failure",
                                "Trivy scan failed",
                                "trivy-scan"
                            )

                            error "Trivy found HIGH/CRITICAL issues in Dockerfile and/or OS packages. Failing pipeline."
                        }
                        else {

                            utils.updateCommitStatus(
                                "success",
                                "Trivy scan successful",
                                "trivy-scan"
                            )
                        }
                    }
                }
            }

            // ==========================================
            // ECR IMAGE PUSH
            // ORIGINAL FUNCTIONALITY RETAINED
            // ==========================================

            stage('ECR Image push') {
                steps {
                    script {

                        // AWS authentication

                        try {
                            withAWS(
                                credentials: 'aws-creds',
                                region: 'us-east-1'
                            ) {
                                sh """
                                    aws ecr get-login-password --region us-east-1 | docker login --username AWS --password-stdin ${acc_id}.dkr.ecr.us-east-1.amazonaws.com

                                    docker push ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${appVersion}
                                """
                            }

                            utils.updateCommitStatus(
                                "success",
                                "image push successful",
                                "push-image"
                            )
                        }
                        catch (Exception e) {

                            utils.updateCommitStatus(
                                "failure",
                                "image push failed",
                                "push-image"
                            )

                            throw e
                        }
                    }
                }
            }

            // ==========================================
            // DEPLOYMENT
            // ==========================================

            stage('Deploy') {
                steps {
                    script {
                        try {
                            withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                                sh """
                                    aws eks update-kubeconfig --region us-east-1 --name roboshop
                                    cd helm
                                    helm upgrade --install ${component} . -f values-dev.yaml --namespace roboshop-dev --set-string deployment.imageVersion=${env.appVersion} --wait --timeout 5m
                                    kubectl rollout status deployment/${component} -n roboshop-dev --timeout=2m
                                """
                            }
                            utils.updateCommitStatus("success", "dev deploy success", "dev-deploy")
                        }
                        catch (Exception e) {
                            utils.updateCommitStatus("failure", "dev deploy failed", "dev-deploy")
                            throw e
                        }
                    }
                }
            }
            stage('api-tests'){
                steps{
                    script{
                        try{
                            build job: 'ROBOSHOP/catalogue-api-tests',
                            wait: true, // shoud wait
                            propagate: true, // downstream errors are considered as upstream errors too
                            parameters: [
                                string(name: 'NAMESPACE', value: 'roboshop-dev'),
                                string(name: 'COMMIT_ID', value: env.GIT_COMMIT )
                            ]
                            utils.updateCommitStatus("success", "api tests success", "api-tests")
                        }
                        catch(Exception e){
                            utils.updateCommitStatus("failure", "api tests failed", "api-tests")
                            throw e
                        }
                        
                    }
                }
            }
            stage('raise-pr') {
                when {
                    not { branch 'main' }
                }
                steps {
                    script {
                        try {
                            utils.createPullRequest('main', "${component}: ${env.BRANCH_NAME} -> main", "Automated PR after successful dev-deploy and api-tests.\n\nBuild: ${env.BUILD_URL}console")
                            utils.updateCommitStatus('success', 'PR raised/verified', 'raise-pr')
                        }
                        catch (Exception e) {
                            utils.updateCommitStatus('failure', 'Failed to raise PR', 'raise-pr')
                            throw e
                        }
                    }
                }
            }
            /* stage('Raise PR') {
                steps {
                    script {
                        utils.createPullRequest('main')
                    }
                }
            } */
        } // End of stages

        // ==========================================
        // POST BUILD ACTIONS
        // ORIGINAL FUNCTIONALITY RETAINED
        // ==========================================

        post { 
            always { 
                echo 'I will always say Hello again!'
            }
            success {
                slackSend channel: '#jenkins-alerts',
                        color: 'good',
                        message: "SUCCESS: Job '${env.JOB_NAME}' (${env.BUILD_NUMBER}) [ <${env.BUILD_URL}|View Build> ]"
            }
            failure { 
                slackSend channel: '#jenkins-alerts',
                      color: 'danger',
                      message: "FAILED: Job '${env.JOB_NAME}' (${env.BUILD_NUMBER}) [ <${env.BUILD_URL}|View Build> ]"
            }
        }
    } // End of pipeline
} // End of call
