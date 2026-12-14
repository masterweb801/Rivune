#!/usr/bin/env bash
set -euo pipefail

: "${ACCESS_TOKEN:?Missing Google OAuth access token}"
: "${VERSION_CODE:?Missing app version code}"
: "${VERSION_NAME:?Missing app version name}"
: "${APK_URL:?Missing APK download URL}"
: "${APK_SHA256:?Missing APK SHA-256}"
: "${RELEASE_NOTES:?Missing release notes}"

if ! [[ "$VERSION_CODE" =~ ^[0-9]+$ ]]; then
  echo "::error::VERSION_CODE must be numeric"
  exit 1
fi
if ! [[ "$APK_SHA256" =~ ^[a-fA-F0-9]{64}$ ]]; then
  echo "::error::APK_SHA256 must contain exactly 64 hexadecimal characters"
  exit 1
fi
case "$APK_URL" in
  https://github.com/masterweb801/Rivune/releases/download/*) ;;
  *) echo "::error::Refusing unexpected APK URL"; exit 1 ;;
esac

API="https://firebaseremoteconfig.googleapis.com/v1/projects/rivune-ee193/remoteConfig"
HEADERS="$(mktemp)"
TEMPLATE="$(mktemp)"
UPDATED="$(mktemp)"
trap 'rm -f "$HEADERS" "$TEMPLATE" "$UPDATED"' EXIT

# Firebase requires gzip negotiation for the Remote Config GET response to include ETag.
# --compressed sends Accept-Encoding and transparently decompresses the JSON body.
curl --compressed --fail --silent --show-error \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Accept: application/json" \
  -D "$HEADERS" "$API" -o "$TEMPLATE"

# HTTP header names are case-insensitive. Compare explicitly instead of
# relying on the non-portable awk IGNORECASE extension.
ETAG="$(awk 'tolower($1) == "etag:" {gsub(/\r/, "", $2); value=$2} END {print value}' "$HEADERS")"
if [[ -z "$ETAG" ]]; then
  HTTP_STATUS="$(awk '/^HTTP\// {status=$0} END {print status}' "$HEADERS")"
  HEADER_NAMES="$(awk 'NF && $1 ~ /:$/ {name=$1; sub(/:$/, "", name); print name}' "$HEADERS" | sort -fu | paste -sd ', ' -)"
  echo "::error::Firebase Remote Config response had no readable ETag. HTTP status: ${HTTP_STATUS:-unknown}. Response headers: ${HEADER_NAMES:-none}"
  exit 1
fi

for key in latest_version_code latest_version_name apk_url apk_sha256 required_version_code release_notes; do
  if ! jq -e --arg key "$key" '.parameters[$key] != null' "$TEMPLATE" >/dev/null; then
    echo "::error::Remote Config parameter '$key' is missing; refusing to publish"
    exit 1
  fi
done

jq \
  --arg code "$VERSION_CODE" \
  --arg name "$VERSION_NAME" \
  --arg url "$APK_URL" \
  --arg hash "${APK_SHA256,,}" \
  --arg notes "$RELEASE_NOTES" \
  '.parameters.latest_version_code.defaultValue.value = $code
   | .parameters.latest_version_name.defaultValue.value = $name
   | .parameters.apk_url.defaultValue.value = $url
   | .parameters.apk_sha256.defaultValue.value = $hash
   | .parameters.required_version_code.defaultValue.value = $code
   | .parameters.release_notes.defaultValue.value = $notes' \
  "$TEMPLATE" > "$UPDATED"

# Validate the complete template first; this does not publish it.
curl --fail --silent --show-error -X PUT "${API}?validate_only=true" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Content-Type: application/json; UTF-8" \
  -H "If-Match: $ETAG" \
  --data-binary "@$UPDATED" >/dev/null

# Publish with the same ETag so concurrent console edits are not overwritten.
curl --fail --silent --show-error -X PUT "$API" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Content-Type: application/json; UTF-8" \
  -H "If-Match: $ETAG" \
  --data-binary "@$UPDATED" >/dev/null

echo "Published Remote Config metadata for RIVUNE $VERSION_NAME (versionCode $VERSION_CODE)."
echo "updates_enabled and minimum_supported_version_code were left unchanged."
