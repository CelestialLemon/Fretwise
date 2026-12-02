#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

repo=CelestialLemon/Fretwise
environment=release
endpoint="repos/$repo/environments/$environment"
keystore="${1:-$HOME/.keys/fretwise-release.p12}"
alias=fretwise

for tool in gh keytool openssl base64; do
  command -v "$tool" >/dev/null || { echo "Missing required tool: $tool" >&2; exit 1; }
done

gh auth status --hostname github.com >/dev/null
[[ $(gh api "repos/$repo" --jq '.permissions.admin') == true ]] || {
  echo "Use a GitHub login with admin access to $repo." >&2; exit 1;
}
gh api "repos/$repo/contents/.github/workflows/release.yml?ref=main" --silent || {
  echo "Merge the release workflow into main before adding signing credentials." >&2; exit 1;
}

# Create an empty, restricted environment if needed. Never change an existing
# environment's access policy or replace an existing signing identity.
env_names=$(gh api "repos/$repo/environments" --paginate --jq '.environments[].name')
if ! grep -Fxq "$environment" <<< "$env_names"; then
  gh api --method PUT "$endpoint" --input - --silent <<'JSON'
{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}
JSON
fi

[[ $(gh api "$endpoint" --jq '.deployment_branch_policy.custom_branch_policies') == true ]] || {
  echo "Configure the release environment to allow only the main branch, then retry." >&2; exit 1;
}
policies=$(gh api "$endpoint/deployment-branch-policies" --paginate --jq '.branch_policies[] | [.type, .name] | @tsv')
if [[ -z "$policies" ]]; then
  gh api --method POST "$endpoint/deployment-branch-policies" -f name=main -f type=branch --silent
  policies=$(gh api "$endpoint/deployment-branch-policies" --paginate --jq '.branch_policies[] | [.type, .name] | @tsv')
fi
[[ "$policies" == $'branch\tmain' ]] || {
  echo "The release environment must allow exactly one deployment branch: main." >&2; exit 1;
}

secret_names=$(gh secret list --repo "$repo" --env "$environment" --json name --jq '.[].name')
cert=$(gh variable list --repo "$repo" --env "$environment" --json name,value --jq '.[] | select(.name == "FRETWISE_CERT_SHA256") | .value')
new_key=false
if [[ ! -f "$keystore" ]]; then
  if [[ -n "$cert" ]] || grep -Eq '^FRETWISE_(KEYSTORE_B64|KEYSTORE_PASSWORD)$' <<< "$secret_names"; then
    echo "Signing is already configured or partially configured. Use the original keystore; do not generate another." >&2
    exit 1
  fi
  new_key=true
fi

echo "Enter the Fretwise signing password from your password manager, not your GitHub or Bitwarden login password."
IFS= read -r -s -p "Signing password: " FRETWISE_KEYSTORE_PASSWORD </dev/tty
echo
[[ ${#FRETWISE_KEYSTORE_PASSWORD} -ge 16 ]] || { echo "Use a generated password of at least 16 characters." >&2; exit 1; }
export FRETWISE_KEYSTORE_PASSWORD
trap 'unset FRETWISE_KEYSTORE_PASSWORD confirmation' EXIT

if [[ "$new_key" == true ]]; then
  IFS= read -r -s -p "Repeat signing password: " confirmation </dev/tty
  echo
  [[ "$confirmation" == "$FRETWISE_KEYSTORE_PASSWORD" ]] || { echo "Passwords did not match." >&2; exit 1; }
  unset confirmation
  mkdir -p "$(dirname "$keystore")"
  keytool -genkeypair -storetype PKCS12 -keystore "$keystore" -alias "$alias" -keyalg RSA -keysize 3072 \
    -validity 10000 -dname 'CN=Fretwise Release' -storepass:env FRETWISE_KEYSTORE_PASSWORD
fi

fingerprint=$(keytool -exportcert -keystore "$keystore" -alias "$alias" -storepass:env FRETWISE_KEYSTORE_PASSWORD |
  openssl dgst -sha256 -r | awk '{print $1}')
[[ "$fingerprint" =~ ^[0-9a-f]{64}$ ]] || { echo "Could not verify the signing certificate." >&2; exit 1; }
if [[ -n "$cert" && "$cert" != "$fingerprint" ]]; then
  echo "The local key does not match GitHub's recorded certificate. Nothing was replaced." >&2
  exit 1
fi
if [[ -z "$cert" ]] && grep -Eq '^FRETWISE_(KEYSTORE_B64|KEYSTORE_PASSWORD)$' <<< "$secret_names"; then
  echo "Signing secrets exist without a recorded certificate. Check the existing signing setup before changing them." >&2
  exit 1
fi

printf 'Keystore: %s\nCertificate SHA-256: %s\n' "$keystore" "$fingerprint"
IFS= read -r -p "Back up the keystore and save its password in Bitwarden. Type BACKED UP to continue: " confirmation </dev/tty
[[ "$confirmation" == "BACKED UP" ]] || { echo "Stopped before uploading any signing credentials." >&2; exit 1; }

# Record the public identity first so a partial upload can only be retried
# with this exact keystore. Values go through stdin, never command arguments.
gh variable set FRETWISE_CERT_SHA256 --repo "$repo" --env "$environment" --body "$fingerprint"
if ! grep -Fxq FRETWISE_KEYSTORE_B64 <<< "$secret_names"; then
  base64 < "$keystore" | gh secret set FRETWISE_KEYSTORE_B64 --repo "$repo" --env "$environment"
fi
if ! grep -Fxq FRETWISE_KEYSTORE_PASSWORD <<< "$secret_names"; then
  printf '%s' "$FRETWISE_KEYSTORE_PASSWORD" | gh secret set FRETWISE_KEYSTORE_PASSWORD --repo "$repo" --env "$environment"
fi
gh secret list --repo "$repo" --env "$environment"
echo "Release signing credentials are configured. Run the Fretwise release workflow from main to verify."
