def call (Map configMap){
    pipeline {
        agent { 
            node { 
                label 'ROBOSHOP' 
            } 
        }
        environment {
            def appVersion = ""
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
                        appVersion = packageJson.version
                        echo "The application version is: ${appVersion}"
                        
                    }
                }
            }
            stage('Dev Deploy') {
                steps {
                    script {
                        try{
                            withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                                sh """
                                    aws eks update-kubeconfig --region us-east-1 --name roboshop
                                    cd helm
                                    helm upgrade --install ${component} -f values-dev.yaml -n roboshop-dev \
                                    --set deployment.imageVersion=${appVersion} \
                                    --wait --timeout 5m .

                                    kubectl rollout status deployment/${component} -n roboshop-dev --timeout=2m
                                """
                            }
                            utils.updateCommitStatus("success", "dev deploy succcess", "dev-deploy")
                        }
                        catch(Exception e){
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
            stage('promote-image'){
                steps{
                    script{
                        withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                            sh """
                                docker pull ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${appVersion}
                                docker tag ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${appVersion} ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${env.GIT_COMMIT}
                                docker push ${acc_id}.dkr.ecr.us-east-1.amazonaws.com/${project}/${component}:${env.GIT_COMMIT}
                            """
                        }
                    }
                }
            }

            stage('Jira Update') {
                steps {
                    script {
                        echo "Updating Jira issue ROBO123-1..."

                        def response = jiraAddComment(
                            site: 'roboshop-jira',
                            idOrKey: 'ROBO123-1',
                            input: [
                                body: """Jenkins Pipeline Update

            Project: RoboShop
            Branch: ${env.BRANCH_NAME}
            Build Number: ${env.BUILD_NUMBER}
            Build Status: ${currentBuild.currentResult}
            Jenkins Build URL: ${env.BUILD_URL}
            """
                            ]
                        )

                        if (!response.successful) {
                            error "Failed to update Jira: ${response.message}"
                        }

                        echo "Jira updated successfully. HTTP Code: ${response.code}"
                    }
                }
            }

        }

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
    }
}