
def updateJiraStatus(String targetStatus) {
    def issue = jiraGetIssue(
        idOrKey: 'ROBO123-1',
        site: 'roboshop-jira'
    )

    def currentStatus = issue.data?.fields?.status?.name

    if (currentStatus == targetStatus) {
        echo "Jira is already in ${targetStatus}"
        return
    }

    def response = jiraGetIssueTransitions(
        idOrKey: 'ROBO123-1',
        site: 'roboshop-jira'
    )

    def availableTransitions = response.data.transitions

    def selectedTransition = availableTransitions.find {
        it.to?.name?.equalsIgnoreCase(targetStatus)
    }

    if (!selectedTransition) {
        def available = availableTransitions.collect {
            "${it.name} -> ${it.to?.name}"
        }.join(', ')

        error "No Jira transition to '${targetStatus}'. Available: ${available}"
    }

    jiraTransitionIssue(
        idOrKey: 'ROBO123-1',
        input: [
            transition: [
                id: selectedTransition.id.toString()
            ]
        ],
        site: 'roboshop-jira'
    )

    echo "Jira status updated to ${targetStatus}"
}


def call(Map configMap) {
    pipeline {
        agent {
            node {
                label 'ROBOSHOP'
            }
        }

        parameters {
            string(
                name: 'IMAGE_TAG',
                defaultValue: '',
                description: 'Enter the Catalogue image Git commit SHA'
            )
        }

        options {
            disableConcurrentBuilds()
            timeout(time: 30, unit: 'MINUTES')
        }

        environment {
            acc_id = '722741356463'
            project = 'roboshop'
            component = 'catalogue'
            namespace = 'roboshop-uat'
        }

        stages {

            stage('Validate Image Tag') {
                steps {
                    script {
                        if (!params.IMAGE_TAG?.trim()) {
                            error 'IMAGE_TAG is required.'
                        }
                    }
                }
            }

            stage('Update Jira - UAT In Progress') {
                steps {
                    script {
                        updateJiraStatus('UAT In Progress')
                    }
                }
            }

            stage('Checkout Catalogue') {
                steps {
                    git branch: 'main',
                        url: 'https://github.com/mostandmore4u/catalogue.git'
                }
            }

            stage('Deploy to UAT') {
                steps {
                    script {
                        withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                            sh """
                                aws eks update-kubeconfig \
                                    --region us-east-1 \
                                    --name roboshop

                                helm upgrade --install catalogue ./helm \
                                    -f ./helm/values-uat.yaml \
                                    -n ${namespace} \
                                    --set deployment.imageVersion=${params.IMAGE_TAG} \
                                    --wait --timeout 5m

                                kubectl rollout status deployment/catalogue \
                                    -n ${namespace} --timeout=3m
                            """
                        }
                    }
                }
            }

            stage('UAT Regression Tests') {
                steps {
                    script {
                        build job: 'ROBOSHOP/roboshop-regression-tests',
                            wait: true,
                            propagate: true,
                            parameters: [
                                string(name: 'NAMESPACE', value: 'roboshop-uat'),
                                string(name: 'COMMIT_ID', value: params.IMAGE_TAG)
                            ]
                    }
                }
            }
        }

        post {
            success {
                script {
                    try {
                        updateJiraStatus('UAT Done')
                    } catch (e) {
                        echo "WARNING: Jira UAT success update failed: ${e.message}"
                    }
                }

                slackSend channel: '#jenkins-alerts',
                    color: 'good',
                    message: "UAT SUCCESS: ${env.JOB_NAME} #${env.BUILD_NUMBER} - ${env.BUILD_URL}"
            }

            failure {
                script {
                    try {
                        updateJiraStatus('Trigger UAT')
                    } catch (e) {
                        echo "WARNING: Jira UAT failure update failed: ${e.message}"
                    }
                }

                slackSend channel: '#jenkins-alerts',
                    color: 'danger',
                    message: "UAT FAILED: ${env.JOB_NAME} #${env.BUILD_NUMBER} - ${env.BUILD_URL}"
            }
        }
    }
}
