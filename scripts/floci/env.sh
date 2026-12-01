# Source this file (". scripts/floci/env.sh") before any aws/cdk command of the spike. It points every SDK and CLI
# at Floci and replaces the real AWS profile and files with dummy values, so a command that ignores the endpoint
# fails with invalid keys instead of reaching the real account.
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
export AWS_REGION=eu-north-1
export AWS_DEFAULT_REGION=eu-north-1
unset AWS_PROFILE AWS_SESSION_TOKEN
export AWS_CONFIG_FILE=/dev/null
export AWS_SHARED_CREDENTIALS_FILE=/dev/null
