#!/usr/bin/env bash
# Deploy the bulk resulting service by hand into one Common Platform stack with the shared
# springboot-app Helm chart. Automates doc/runbooks/manual-ste-deploy.md.
#
# Usage: scripts/deploy-ste.sh <env> <stack> [--tag <image tag>] [--dry-run] [--yes]
#   e.g. scripts/deploy-ste.sh ste 42 --dry-run
#
# Environment-specific values (domain, registry, key vault, secret names, cluster) are not kept in
# this repository. Put them in ~/.config/bulkresulting/<env>-<NN>.env (see
# scripts/ste-deploy.env.example) or export them in the shell; the script stops and lists any that
# are missing. Host names follow the stack pattern <env>ccm<NN>[-internal].ingress01.<DOMAIN>.
# No secret values are used: Key Vault objects are referenced by name only.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VALUES_TEMPLATE="$REPO_ROOT/doc/runbooks/manual-ste-values.yaml"
RELEASE=bulkresulting-service
CHART_VERSION="${CHART_VERSION:-1.2.24}"
IMAGE_REPO_PATH=hmcts/service-cp-crime-hearing-bulk-resulting-service

die() { echo "ERROR: $*" >&2; exit 1; }
info() { echo "==> $*"; }

usage() { sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

# ---- arguments ----------------------------------------------------------------------------
[[ $# -ge 2 ]] || usage 1
ENV_NAME="$1"; STACK="$2"; shift 2
IMAGE_TAG="${IMAGE_TAG:-}"; DRY_RUN=false; ASSUME_YES=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --tag) IMAGE_TAG="${2:?--tag needs a value}"; shift 2 ;;
    --dry-run) DRY_RUN=true; shift ;;
    --yes) ASSUME_YES=true; shift ;;
    -h|--help) usage 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done
[[ "$ENV_NAME" =~ ^[a-z]+$ ]] || die "env must be lower-case letters, e.g. ste"
[[ "$STACK" =~ ^[0-9]{1,2}$ ]] || die "stack must be a number, e.g. 42"
STACK=$(printf '%02d' "$((10#$STACK))")

for tool in az kubectl helm envsubst curl; do
  command -v "$tool" >/dev/null || die "$tool is not installed"
done

# ---- settings: private per-stack file, then derived values -------------------------------
SETTINGS_FILE="${BULKRESULTING_DEPLOY_ENV_FILE:-$HOME/.config/bulkresulting/${ENV_NAME}-${STACK}.env}"
if [[ -f "$SETTINGS_FILE" ]]; then
  info "Settings from $SETTINGS_FILE"
  # shellcheck source=/dev/null
  source "$SETTINGS_FILE"
fi

required=(DOMAIN ACR_NAME KEY_VAULT_NAME DATASOURCE_PASSWORD_SECRET PG_ADMIN_PASSWORD_SECRET
          PGSQLADMIN_PASSWORD_SECRET PG_READONLY_PASSWORD_SECRET EXPECTED_CONTEXT AKS_RESOURCE_GROUP)
missing_settings=()
for name in "${required[@]}"; do
  [[ -n "${!name:-}" ]] || missing_settings+=("$name")
done
[[ ${#missing_settings[@]} -eq 0 ]] \
  || die "missing settings: ${missing_settings[*]}. Set them in $SETTINGS_FILE (see scripts/ste-deploy.env.example)."

: "${NAMESPACE:=ns-${ENV_NAME}-ccm-${STACK}}"
: "${INGRESS_HOST:=${ENV_NAME}ccm${STACK}.ingress01.${DOMAIN}}"
: "${CP_BASE_URL:=http://${ENV_NAME}ccm${STACK}-internal.ingress01.${DOMAIN}}"
: "${DB_HOST:=postgres-postgresql}"
: "${AKS_NAME:=$EXPECTED_CONTEXT}"

# ---- 1. cluster and namespace -------------------------------------------------------------
CURRENT_CONTEXT="$(kubectl config current-context)"
[[ "$CURRENT_CONTEXT" == "$EXPECTED_CONTEXT" ]] \
  || die "kubectl context is '$CURRENT_CONTEXT', expected '$EXPECTED_CONTEXT' for ${ENV_NAME}-${STACK}. Switch context (or set EXPECTED_CONTEXT) and re-run."
kubectl get namespace "$NAMESPACE" >/dev/null 2>&1 || die "namespace $NAMESPACE not found on $CURRENT_CONTEXT"
info "Target: $NAMESPACE on $CURRENT_CONTEXT"

if ! kubectl -n "$NAMESPACE" get deploy usersgroups-service-wildfly-app \
     -o jsonpath='{.status.readyReplicas}' 2>/dev/null | grep -q '[1-9]'; then
  echo "WARNING: usersgroups is not ready in $NAMESPACE (stack scaled down overnight?)." >&2
  echo "         Start it with cpp-dev-environment/scripts/aks-scale.sh start -e $((10#$STACK))" >&2
fi

# ---- 2. identity and tenant (derived, not configured) -------------------------------------
MANAGED_IDENTITY_CLIENT_ID="$(kubectl -n "$NAMESPACE" get configmap springboot-identity-settings \
  -o jsonpath='{.data.clientId}' 2>/dev/null || true)"
[[ -n "$MANAGED_IDENTITY_CLIENT_ID" ]] || die "no clientId in configmap springboot-identity-settings in $NAMESPACE"
TENANT_ID="${TENANT_ID:-$(az account show --query tenantId -o tsv)}"
OIDC_ISSUER_URL="${OIDC_ISSUER_URL:-$(az aks show -g "$AKS_RESOURCE_GROUP" -n "$AKS_NAME" \
  --query oidcIssuerProfile.issuerUrl -o tsv)}"
[[ -n "$OIDC_ISSUER_URL" ]] || die "could not read the OIDC issuer of $AKS_NAME (set OIDC_ISSUER_URL)"

# ---- 3. Key Vault objects must exist (names only; values are never read) ------------------
missing=()
for secret in "$DATASOURCE_PASSWORD_SECRET" "$PG_ADMIN_PASSWORD_SECRET" \
              "$PGSQLADMIN_PASSWORD_SECRET" "$PG_READONLY_PASSWORD_SECRET"; do
  found="$(az keyvault secret list --vault-name "$KEY_VAULT_NAME" \
    --query "[?name=='$secret'].name" -o tsv 2>/dev/null || true)"
  [[ "$found" == "$secret" ]] || missing+=("$secret")
done
if [[ ${#missing[@]} -gt 0 ]]; then
  echo "Missing in Key Vault $KEY_VAULT_NAME: ${missing[*]}" >&2
  echo "The pod cannot start without them. Create the datasource password with any generated value," >&2
  echo "e.g.  az keyvault secret set --vault-name $KEY_VAULT_NAME --name $DATASOURCE_PASSWORD_SECRET --value \"\$(openssl rand -base64 24)\" -o none" >&2
  $DRY_RUN || die "create the missing objects first"
fi

# ---- 4. image tag from the live ACR listing -----------------------------------------------
az acr login -n "$ACR_NAME" >/dev/null
# Helm keeps its own registry credentials; log it in with a short-lived ACR token (read from
# stdin, never printed).
az acr login -n "$ACR_NAME" --expose-token --query accessToken -o tsv \
  | helm registry login "${ACR_NAME}.azurecr.io" \
      --username 00000000-0000-0000-0000-000000000000 --password-stdin >/dev/null
if [[ -z "$IMAGE_TAG" ]]; then
  IMAGE_TAG="$(az acr repository show-tags -n "$ACR_NAME" --repository "$IMAGE_REPO_PATH" \
    --orderby time_desc --top 1 -o tsv)"
  [[ -n "$IMAGE_TAG" ]] || die "no tags found for $IMAGE_REPO_PATH in $ACR_NAME"
  info "Newest image tag in ACR: $IMAGE_TAG"
else
  az acr repository show-tags -n "$ACR_NAME" --repository "$IMAGE_REPO_PATH" -o tsv \
    | grep -qx "$IMAGE_TAG" || die "tag $IMAGE_TAG not found in $ACR_NAME/$IMAGE_REPO_PATH"
fi
CURRENT_TAG="$(helm get values "$RELEASE" -n "$NAMESPACE" -o json 2>/dev/null \
  | sed -n 's/.*"tag":"\([^"]*\)".*/\1/p' || true)"
info "Currently deployed: ${CURRENT_TAG:-<not installed>}"

# ---- 5. chart -----------------------------------------------------------------------------
CHART="oci://${ACR_NAME}.azurecr.io/charts/springboot-app"
helm show chart "$CHART" --version "$CHART_VERSION" >/dev/null \
  || die "chart springboot-app $CHART_VERSION not found in $ACR_NAME"

# ---- 6. render and check ------------------------------------------------------------------
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
VALUES_FILE="$WORK_DIR/values.yaml"
export ACR_NAME IMAGE_TAG INGRESS_HOST CP_BASE_URL DB_HOST KEY_VAULT_NAME \
  DATASOURCE_PASSWORD_SECRET PG_ADMIN_PASSWORD_SECRET PGSQLADMIN_PASSWORD_SECRET \
  PG_READONLY_PASSWORD_SECRET OIDC_ISSUER_URL TENANT_ID MANAGED_IDENTITY_CLIENT_ID
envsubst < "$VALUES_TEMPLATE" > "$VALUES_FILE"
if grep -n '\${' "$VALUES_FILE"; then die "unfilled placeholders above"; fi
helm template "$RELEASE" "$CHART" --version "$CHART_VERSION" -n "$NAMESPACE" \
  -f "$VALUES_FILE" > "$WORK_DIR/rendered.yaml"

cat <<EOF

Release      : $RELEASE (chart springboot-app $CHART_VERSION)
Namespace    : $NAMESPACE   (context $CURRENT_CONTEXT)
Image        : $ACR_NAME.azurecr.io/$IMAGE_REPO_PATH:$IMAGE_TAG
Ingress host : $INGRESS_HOST
CP base URL  : $CP_BASE_URL
Database     : bulkresulting on $DB_HOST
Key Vault    : $KEY_VAULT_NAME ($DATASOURCE_PASSWORD_SECRET, $PG_ADMIN_PASSWORD_SECRET, $PGSQLADMIN_PASSWORD_SECRET, $PG_READONLY_PASSWORD_SECRET)
Routes       : $(grep -A3 'uri:' "$WORK_DIR/rendered.yaml" | grep -o 'prefix: *[^ ]*' | sort -u | tr '\n' ' ')
EOF

if $DRY_RUN; then
  info "Dry run: rendered manifests are valid; nothing deployed."
  exit 0
fi

if ! $ASSUME_YES; then
  read -r -p "Deploy $IMAGE_TAG to $NAMESPACE? [y/N] " answer
  [[ "$answer" =~ ^[Yy]$ ]] || die "cancelled"
fi

# ---- 7. install or upgrade ----------------------------------------------------------------
helm upgrade --install "$RELEASE" "$CHART" --version "$CHART_VERSION" -n "$NAMESPACE" \
  -f "$VALUES_FILE" --wait --timeout 10m

# ---- 8. verify ----------------------------------------------------------------------------
DEPLOYMENT="${RELEASE}-springboot-app"
kubectl -n "$NAMESPACE" rollout status "deploy/$DEPLOYMENT" --timeout=5m
kubectl -n "$NAMESPACE" get pods -l "app.kubernetes.io/instance=$RELEASE"

LOCAL_PORT=14550
kubectl -n "$NAMESPACE" port-forward "deploy/$DEPLOYMENT" "$LOCAL_PORT:4550" >/dev/null 2>&1 &
PF_PID=$!
trap 'kill $PF_PID 2>/dev/null || true; rm -rf "$WORK_DIR"' EXIT
sleep 3
READINESS="$(curl -s "http://localhost:$LOCAL_PORT/bulkresulting/actuator/health/readiness" || true)"
echo "Readiness: ${READINESS:-<no answer>}"
[[ "$READINESS" == *'"UP"'* ]] || echo "WARNING: readiness is not UP; check: kubectl -n $NAMESPACE logs deploy/$DEPLOYMENT" >&2

cat <<EOF

Deployed. Roll back with:
  helm history $RELEASE -n $NAMESPACE
  helm rollback $RELEASE <revision> -n $NAMESPACE
EOF
