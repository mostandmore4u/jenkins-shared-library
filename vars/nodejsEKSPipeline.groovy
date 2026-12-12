def call (Map configMap){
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
        /* parameters {
            string(name: 'PERSON', defaultValue: 'Mr Jenkins', description: 'Who should I say hello to?')
            text(name: 'BIOGRAPHY', defaultValue: '', description: 'Enter some information about the person')
            booleanParam(name: 'DEPLOY', defaultValue: true, description: 'Toggle this value')
            choice(name: 'CHOICE', choices: ['One', 'Two', 'Three'], description: 'Pick something')
            password(name: 'PASSWORD', defaultValue: 'SECRET', description: 'Enter a password')
        } */
        // Build
        stages {
            stage('Read version'){
                steps{
                    script {
                        def packageJson = readJSON file: 'package.json'
                        // Extract the version property
                        env.appVersion = packageJson.version
                        echo "The application version is: ${env.appVersion}"
                    }
                }
            }
            stage('Install Dependencies') {
                steps {
                    script {
                        sh """
                            npm install
                        """
                    } 
                }
            }
             // this command gives us coverage report and test cases report, sonarqube access this to check quality gate
            stage('Unit tests') {
                steps {
                    script {
                        try{
                            sh """
                                npm test
                            """
                            utils.updateCommitStatus("success", "unit tests are successful", "unit-tests")
                        }
                        catch(Exception e){
                            utils.updateCommitStatus("failiure", "unit tests are failed", "unit-tests")
                        }
                    } 
                }
            }
            stage('SonarQube Analysis') {
                steps {
                    // 'My SonarQube Server' must match the name configured in Jenkins System Settings
                    script {
                        def scannerHome = tool 'sonar-8'
                        echo "Scanner home: ${scannerHome}"
                        withSonarQubeEnv('sonar-server') {
                            sh "${scannerHome}/bin/sonar-scanner"
                        }
                    }
                }
            }
            stage('SonarQube Quality Gate') {
                steps {
                    timeout(time: 10, unit: 'MINUTES') {
                        script {
                            def qg = waitForQualityGate() // Pauses pipeline
                            if (qg.status != 'OK') {
                                utils.updateCommitStatus("failure", "sonar scan are failed", "sonar-scan")
                                error "Pipeline aborted: ${qg.status}"
                            }
                           else{
                                utils.updateCommitStatus("success", "sonar scan are successful", "sonar-scan")
                            } 
                        }
                    }
                }
            }
            stage('Check Dependabot Alerts') {
                steps {
                    script{
                        try{
                            withCredentials([string(credentialsId: 'github-token', variable: 'GH_TOKEN')]) {
                            
                                sh '''
                                    set -e

                                    REPO="${org}/${component}"

                                    curl -s -L \
                                    -H "Accept: application/vnd.github+json" \
                                    -H "Authorization: Bearer ${GH_TOKEN}" \
                                    -H "X-GitHub-Api-Version: 2026-03-10" \
                                    "https://api.github.com/repos/${REPO}/dependabot/alerts?state=open" \
                                    -o alerts.json

                                    echo "---- Open Dependabot Alerts ----"
                                    jq -r '.[] | "\\(.number)\\t\\(.security_vulnerability.severity)\\t\\(.dependency.package.name)\\t\\(.security_advisory.ghsa_id)"' alerts.json

                                    HIGH_CRITICAL_COUNT=$(jq '[.[] | select(.security_vulnerability.severity == "high" or .security_vulnerability.severity == "critical")] | length' alerts.json)

                                    echo "High/Critical alert count: ${HIGH_CRITICAL_COUNT}"

                                    if [ "$HIGH_CRITICAL_COUNT" -gt 0 ]; then
                                        echo "❌ Found ${HIGH_CRITICAL_COUNT} High/Critical severity dependency alert(s). Failing build."
                                        
                                        exit 1
                                    else
                                        echo "✅ No High/Critical dependency alerts found."  
                                    fi
                                '''
                                utils.updateCommitStatus("success", "library scan success", "library-scan")
                            
                            }
                        }
                        catch (Exception e){
                                utils.updateCommitStatus("failure", "library scan failed", "library-scan")
                                throw e
                        }
                    } 
                }
            }
 /*            stage('Dependabot Alerts') {
                steps {
                    script {
                        def status = 0
                        withCredentials([string(credentialsId: 'github-token', variable: 'GITHUB_TOKEN')]) {
                            status = sh(returnStatus: true, script: '''
                                set +x
                                HTTP_CODE=$(curl -sS -L -o dependabot-alerts.json -w "%{http_code}" -H "Accept: application/vnd.github+json" -H "Authorization: Bearer $GITHUB_TOKEN" -H "X-GitHub-Api-Version: 2026-03-10" "https://api.github.com/repos/${org}/${component}/dependabot/alerts?state=open&severity=high,critical&per_page=100")
                                if [ "$HTTP_CODE" != "200" ]; then
                                    echo "GitHub API returned HTTP $HTTP_CODE - cannot verify Dependabot alerts"
                                    cat dependabot-alerts.json
                                    exit 2
                                fi
                                node -e '
                                    const alerts = require("./dependabot-alerts.json");
                                    if (!Array.isArray(alerts)) { console.error("Unexpected API response"); process.exit(2); }
                                    const bad = alerts.filter(a => ["high", "critical"].includes(a.security_advisory.severity));
                                    if (bad.length === 0) { console.log("No open high/critical Dependabot alerts"); process.exit(0); }
                                    console.error(`Found ${bad.length} open high/critical Dependabot alert(s):`);
                                    bad.forEach(a => {
                                        const fix = a.security_vulnerability.first_patched_version ? a.security_vulnerability.first_patched_version.identifier : "none";
                                        console.error(` - #${a.number} [${a.security_advisory.severity}] ${a.dependency.package.name} ${a.security_advisory.cve_id || a.security_advisory.ghsa_id} (fixed in ${fix}) ${a.html_url}`);
                                    });
                                    process.exit(1);
                                '
                            ''')
                        }

                        if (status == 0) {
                            utils.updateCommitStatus("success", "library scan success", "library-scan")
                        } else if (status == 1) {
                            utils.updateCommitStatus("failure", "library scan failed: high/critical alerts", "library-scan")
                            error("Dependabot: open high/critical alerts found")
                        } else {
                            utils.updateCommitStatus("error", "library scan could not run", "library-scan")
                            error("Dependabot check could not run (exit code ${status}), see log above")
                        }
                    }
                }
            } */
            stage('Docker Build') {
                steps {
                    script {
                        // in this block we get aws authentication
                        try {
                            withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                                sh """
                                    aws ecr get-login-password --region us-east-1 | docker login --username AWS --password-stdin ${acc_id}.dkr.ecr.us-east-1.amazonaws.com
                                    docker build -t ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${env.appVersion} .
                                """
                            }
                            utils.updateCommitStatus("success", "image build successful", "build-image")
                        }
                        catch(Exception e){
                            utils.updateCommitStatus("failure", "image build failed", "build-image")
                            throw e
                        }
                        
                    }
                }
            }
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
                            utils.updateCommitStatus("failure", "Trivy scan failed", "trivy-scan")
                            error "Trivy found HIGH/CRITICAL issues in Dockerfile and/or OS packages. Failing pipeline."
                        }
                        else {
                            utils.updateCommitStatus("success", "Trivy scan successful", "trivy-scan")
                        }
                    }
                }
            }
            stage('ECR Image push') {
                steps {
                    script {
                        // in this block we get aws authentication
                        try {
                            withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                                sh """
                                    aws ecr get-login-password --region us-east-1 | docker login --username AWS --password-stdin ${acc_id}.dkr.ecr.us-east-1.amazonaws.com
                                    docker push ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${appVersion}
                                """
                            }
                            utils.updateCommitStatus("success", "image push successful", "push-image")
                        }
                        catch(Exception e){
                            utils.updateCommitStatus("failure", "image push failed", "push-image")
                            throw e
                        }
                        
                    }
                }
            }
            stage('Deploy') {
                steps {
                    script {
                        try {
                        withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                            sh """
                                aws eks update-kubeconfig --region us-east-1 --name roboshop
                                cd helm 
                                helm upgrade --install -f values-dev.yaml  -n roboshop-dev \
                                --set deployment.imageVersion=${appVersion} \
                                --wait --timeout 5m \

                                kubectl rollout status deployment/${component} -n roboshop-dev --timeout=2m
                            """
                            }
                            utils.updateCommitStatus("success", "dev deployment successful", "dev-deploy")
                        }
                        catch(Exception e){
                            utils.updateCommitStatus("failure", "dev deployment failed", "dev-deploy")
                            throw e
                        }
                    
                    }
                }
            }

        post { 
            always { 
                echo 'I will always say Hello again!'
            }
            success { 
                echo 'I will run when success'
            }
            failure { 
                echo 'I will Run when it is failed'
            }
        }
    }
)