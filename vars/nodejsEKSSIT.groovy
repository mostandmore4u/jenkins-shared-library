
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
            timeout(time: 20, unit: 'MINUTES')
        }

        environment {
            acc_id = '722741356463'
            project = 'roboshop'
            component = 'catalogue'
            namespace = 'roboshop-sit'
        }

        stages {
            stage('Update Jira - SIT In Progress') {
                steps {
                    script {
                        updateJiraStatus('SIT In Progress')
                    }
                }
            }

            stage('Validate Image Tag') {
                steps {
                    script {
                        if (!params.IMAGE_TAG?.trim()) {
                            error 'IMAGE_TAG is required.'
                        }
                    }
                }
            }

            stage('Checkout Catalogue') {
                steps {
                    git branch: 'main',
                        url: 'https://github.com/mostandmore4u/catalogue.git'
                }
            }

            stage('Deploy to SIT') {
                steps {
                    script {
                        withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                            sh """
                                aws eks update-kubeconfig \
                                    --region us-east-1 \
                                    --name roboshop

                                helm upgrade --install catalogue ./helm \
                                    -f ./helm/values-sit.yaml \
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

            stage('SIT Integration Tests') {
                steps {
                    script {
                        withAWS(credentials: 'aws-creds', region: 'us-east-1') {
                            sh """
                                set -e

                                aws eks update-kubeconfig \
                                    --region us-east-1 \
                                    --name roboshop

                                TEST_POD="sit-integration-test-${env.BUILD_NUMBER}"

                                cleanup() {
                                    echo "Cleaning up test pod: \$TEST_POD"
                                    kubectl delete pod "\$TEST_POD" \
                                        -n ${namespace} \
                                        --ignore-not-found=true \
                                        --wait=true
                                }

                                trap cleanup EXIT

                                echo "Creating temporary SIT test pod..."

                                kubectl run "\$TEST_POD" \
                                    --image=node:20 \
                                    --namespace=${namespace} \
                                    --restart=Never \
                                    --command -- sleep 3600

                                kubectl wait \
                                    --for=condition=Ready \
                                    pod/"\$TEST_POD" \
                                    -n ${namespace} \
                                    --timeout=120s

                                echo "Running integration tests inside EKS..."

                                kubectl exec "\$TEST_POD" \
                                    -n ${namespace} -- bash -c '
                                        set -e

                                        git clone https://github.com/mostandmore4u/roboshop-integration-tests.git

                                        cd roboshop-integration-tests

                                        npm install

                                        export CATALOGUE_URL=http://catalogue.roboshop-sit.svc.cluster.local:8080
                                        export CART_URL=http://cart.roboshop-sit.svc.cluster.local:8080
                                        export USER_URL=http://user.roboshop-sit.svc.cluster.local:8080
                                        export SHIPPING_URL=http://shipping.roboshop-sit.svc.cluster.local:8080
                                        export PAYMENT_URL=http://payment.roboshop-sit.svc.cluster.local:8080

                                        npm test
                                    '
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
                        updateJiraStatus('SIT Done')
                    } catch (e) {
                        echo "WARNING: Jira success status update failed: ${e.message}"
                    }
                }

                slackSend channel: '#jenkins-alerts',
                    color: 'good',
                    message: "SIT SUCCESS: ${env.JOB_NAME} #${env.BUILD_NUMBER} - ${env.BUILD_URL}"
            }

            failure {
                script {
                    try {
                        updateJiraStatus('Trigger SIT')
                    } catch (e) {
                        echo "WARNING: Jira failure status update failed: ${e.message}"
                    }
                }

                slackSend channel: '#jenkins-alerts',
                    color: 'danger',
                    message: "SIT FAILED: ${env.JOB_NAME} #${env.BUILD_NUMBER} - ${env.BUILD_URL}"
            }
        }
    }
}
