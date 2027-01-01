
def updateJiraStatus(String targetStatus) {
    def issueKey = 'ROBO123-1'
    def siteName = 'roboshop-jira'

    def issue = jiraGetIssue(
        idOrKey: issueKey,
        site: siteName
    )

    def currentStatus = issue.data.fields.status.name

    if (currentStatus.equalsIgnoreCase(targetStatus)) {
        echo "Jira is already in ${targetStatus}"
        return
    }

    def response = jiraGetIssueTransitions(
        idOrKey: issueKey,
        site: siteName
    )

    def selectedTransition = response.data.transitions.find {
        it.to?.name?.equalsIgnoreCase(targetStatus)
    }

    if (!selectedTransition) {
        error "Jira transition to '${targetStatus}' not found. Current status: ${currentStatus}"
    }

    jiraTransitionIssue(
        idOrKey: issueKey,
        input: [
            transition: [
                id: selectedTransition.id.toString()
            ]
        ],
        site: siteName
    )

    echo "Jira status updated to ${targetStatus}"
}

def call(Map configMap = [:]) {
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
            timeout(time: 45, unit: 'MINUTES')
        }

        environment {
            acc_id = '722741356463'
            project = 'roboshop'
            component = 'catalogue'
            namespace = 'roboshop-prod'
        }

        stages {

            stage('Validate Image Tag') {
                steps {
                    script {
                        if (!params.IMAGE_TAG?.trim()) {
                            error 'IMAGE_TAG is required'
                        }
                    }
                }
            }

            stage('Production Approval') {
                steps {
                    timeout(time: 30, unit: 'MINUTES') {
                        input(
                            message: "Approve Catalogue deployment to PRODUCTION?\nImage: ${params.IMAGE_TAG}",
                            ok: 'Deploy to PROD'
                        )
                    }
                }
            }

            stage('Update Jira - PROD In Progress') {
                steps {
                    script {
                        updateJiraStatus('PROD In Progress')
                    }
                }
            }

            stage('Checkout Catalogue') {
                steps {
                    git(
                        branch: 'main',
                        url: 'https://github.com/mostandmore4u/catalogue.git'
                    )
                }
            }

            stage('Deploy to PROD') {
                steps {
                    script {
                        withAWS(
                            credentials: 'aws-creds',
                            region: 'us-east-1'
                        ) {
                            sh """
                                set -e

                                aws eks update-kubeconfig \
                                    --region us-east-1 \
                                    --name roboshop

                                helm upgrade --install catalogue ./helm \
                                    -f ./helm/values-prod.yaml \
                                    -n roboshop-prod \
                                    --set deployment.imageVersion=${params.IMAGE_TAG} \
                                    --wait \
                                    --timeout 10m

                                kubectl rollout status deployment/catalogue \
                                    -n roboshop-prod \
                                    --timeout=5m
                            """
                        }
                    }
                }
            }
        }

        post {
            success {
                script {
                    try {
                        updateJiraStatus('Completed')
                    } catch (Exception e) {
                        echo "WARNING: Jira update failed: ${e.message}"
                    }
                }

                slackSend(
                    channel: '#jenkins-alerts',
                    color: 'good',
                    message: "PROD SUCCESS: ${component} deployed successfully. Image: ${params.IMAGE_TAG}"
                )
            }

            failure {
                script {
                    try {
                        updateJiraStatus('Trigger PROD')
                    } catch (Exception e) {
                        echo "WARNING: Jira update failed: ${e.message}"
                    }
                }

                slackSend(
                    channel: '#jenkins-alerts',
                    color: 'danger',
                    message: "PROD FAILED: ${component}. Build: ${env.BUILD_URL}"
                )
            }
        }
    }
}
