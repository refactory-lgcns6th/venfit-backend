// 이 레포의 이미지 넷을 검사하고 만들어 ECR에 올린다. 어느 이미지를 만들지는 Jenkins 작업 이름으로 정한다.
// 파드 틀(venfit-build, venfit-push)과 단계 설명은 venfit-infra-customer의 docs/ci-build.md에 있다. 단위·통합 시험은 DB가 필요해 GitHub 검사(check)에서 돌린다.
// 작업 이름(= ECR 저장소 이름): Dockerfile이 있는 폴더
def folders = [backend: '.', 'erp-adapter': 'erp-adapter', mirror: 'sync', crawler: 'crawler']

pipeline {
  agent none
  options {
    skipDefaultCheckout()
    disableConcurrentBuilds() // 앞 빌드가 늦게 끝나 배포 PR을 옛 다이제스트로 덮어쓰지 않게 한다
  }
  // 내부 ALB라 GitHub 웹훅을 받을 수 없어 바뀐 것이 있는지 5분마다 본다
  triggers { pollSCM('H/5 * * * *') }
  environment {
    // ECR_REGISTRY(<계정 ID>.dkr.ecr.ap-northeast-2.amazonaws.com)와 SBOM_BUCKET은 Jenkins 전역 환경 변수로 받는다
    REGION = 'ap-northeast-2'
    APP    = "${env.JOB_BASE_NAME}"
  }
  stages {
    stage('검사·빌드') {
      agent { label 'venfit-build' } // AWS 권한 없음
      stages {
        stage('코드 받기') {
          steps {
            script {
              if (!env.ECR_REGISTRY || !env.SBOM_BUCKET) { error 'Jenkins 전역 환경 변수 ECR_REGISTRY, SBOM_BUCKET을 넣어 주세요' }
              def dir = folders[env.APP]
              if (!dir) { error "작업 이름을 ${folders.keySet().join(', ')} 중 하나로 바꿔 주세요: ${env.APP}" }
              env.DIR = dir
              def scmVars = checkout scm
              env.BRANCH = scmVars.GIT_BRANCH
              // ECR 태그는 덮어쓸 수 없어 빌드마다 새로 붙인다
              env.IMAGE = "${env.ECR_REGISTRY}/venfit-customer-a/${env.APP}:${env.BUILD_NUMBER}-${scmVars.GIT_COMMIT.take(7)}"
              // 새 커밋을 스스로 찾아 도는 빌드는 마지막 성공 뒤 이미지에 들어가는 파일(.dockerignore)이 바뀌었을 때만 만든다.
              // Build Now는 늘 만든다(대기 중인 자동 빌드와 합쳐져도). 비교할 커밋이 없어졌으면(git 오류) 만든다.
              // 앞 빌드가 성공이 아니면 만든다. 이미지는 올라가고 배포 PR만 실패했을 때 코드를 되돌리면, 마지막 성공과는 차이가 없기 때문이다
              env.PREVIOUS = scmVars.GIT_PREVIOUS_SUCCESSFUL_COMMIT ?: ''
              def polled = currentBuild.getBuildCauses().every { it._class == 'hudson.triggers.SCMTrigger$SCMTriggerCause' }
              env.CHANGED = !polled || !env.PREVIOUS || currentBuild.previousBuild?.result != 'SUCCESS' || sh(returnStatus: true, script: '''
                git diff --quiet "$PREVIOUS" HEAD -- Jenkinsfile .trivyignore.yaml "$DIR/Dockerfile" "$DIR/.dockerignore" \
                  "$DIR/src/main" "$DIR/gradle" "$DIR/gradlew" "$DIR/build.gradle" "$DIR/settings.gradle"
              ''') != 0
              if (env.CHANGED != 'true') { currentBuild.description = '바뀐 것이 없어 만들지 않음' }
            }
          }
        }
        stage('이미지 만들기') {
          when { environment name: 'CHANGED', value: 'true' }
          steps {
            container('semgrep') {
              // 이 변수가 있으면 코드가 /src에 있다고 보고 멈춘다. Jenkins는 작업 폴더에 받는다
              sh 'env -u SEMGREP_IN_DOCKER semgrep scan --config p/default --error --severity ERROR --metrics=off "$DIR"'
            }
            container('trivy') {
              sh 'trivy fs --scanners secret,misconfig --severity HIGH,CRITICAL --exit-code 1 "$DIR"'
            }
            container('buildkit') {
              sh '''
                buildctl build --frontend dockerfile.v0 \
                  --local context="$DIR" --local dockerfile="$DIR" \
                  --output type=docker,name="$IMAGE",dest=image.tar
              '''
            }
            container('trivy') { // 수정판이 있는 HIGH·CRITICAL이면 멈춘다. 빌드마다 취약점 DB(약 1GB)를 새로 받아 기본 제한 5분으로는 모자랄 수 있다
              sh '''
                trivy image --timeout 20m --input image.tar --format cyclonedx --output sbom.cdx.json
                ignore=""; [ -f .trivyignore.yaml ] && ignore="--ignorefile .trivyignore.yaml"
                trivy image --timeout 20m --input image.tar $ignore --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1
              '''
            }
            archiveArtifacts 'sbom.cdx.json'
            stash name: 'image', includes: 'image.tar,sbom.cdx.json'
          }
        }
      }
    }
    stage('푸시') {
      when {
        beforeAgent true
        expression { env.BRANCH in ['main', 'origin/main'] }
        environment name: 'CHANGED', value: 'true'
      }
      agent { label 'venfit-push' } // ECR 푸시와 SBOM 쓰기 권한은 이 파드에만 있다
      steps {
        unstash 'image'
        container('aws') {
          sh '''
            set +x
            pw=$(aws ecr get-login-password --region "$REGION")
            auth=$(printf 'AWS:%s' "$pw" | base64 | tr -d '\\n')
            printf '{"auths":{"%s":{"auth":"%s"}}}' "$ECR_REGISTRY" "$auth" > /docker-config/config.json
          '''
        }
        container('skopeo') {
          sh 'skopeo copy --authfile /docker-config/config.json --digestfile digest.txt docker-archive:image.tar "docker://$IMAGE"'
        }
        container('aws') {
          sh 'aws s3 cp sbom.cdx.json "s3://$SBOM_BUCKET/$APP/$(cut -d: -f2 digest.txt).cdx.json"'
        }
        archiveArtifacts 'digest.txt'
        script { env.DIGEST = readFile('digest.txt').trim() }
      }
    }
    stage('배포 기록') {
      when {
        beforeAgent true
        expression { env.BRANCH in ['main', 'origin/main'] }
        environment name: 'CHANGED', value: 'true'
      }
      agent { label '!venfit-push' } // AWS 권한 없음. any로 두면 비어 있는 푸시 파드가 이 단계를 가져갈 수 있다
      steps {
        // 이미지는 이미 ECR에 있다. 여기서 실패하면 '불안정'으로만 남기고 사람이 digest.txt로 PR을 연다
        catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
          withCredentials([usernamePassword(credentialsId: 'github-deploy', usernameVariable: 'GH_APP', passwordVariable: 'GH_TOKEN')]) {
            sh '''
              git clone --depth 1 https://github.com/refactory-lgcns6th/venfit-deploy.git deploy
              bash deploy/scripts/open_image_pr.sh "$APP" "$DIGEST"
            '''
          }
        }
      }
    }
  }
}
