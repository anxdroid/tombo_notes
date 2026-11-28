#!/usr/bin/env bash
# Test end-to-end: crittografia Tombo ↔ Vaultwarden reale ↔ client ufficiale Bitwarden (bw CLI).
# Richiede: docker compose up -d (servizio su 127.0.0.1:8089), node/npm per la verifica incrociata.
set -euo pipefail
cd "$(dirname "$0")/../.."
URL=${TOMBO_VW_URL:-http://127.0.0.1:8089}
EMAIL="tombo-$(date +%s)@example.com"
PASS='Tombo-Test-Password-123!'
export TOMBO_VW_URL=$URL TOMBO_VW_EMAIL=$EMAIL TOMBO_VW_PASSWORD=$PASS

echo "== 1/3 Tombo: registrazione, note, allegati, organizzazione, condivisione"
TOMBO_VW_PHASE=create ./gradlew :app:testDebugUnitTest --tests '*VaultwardenIntegrationTest*' -q

echo "== 2/3 Bitwarden CLI ufficiale: lettura dati Tombo e creazione di una nota"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
(cd "$WORK" && npm install --silent --no-audit --no-fund @bitwarden/cli@2025.6.1 >/dev/null)
export BITWARDENCLI_APPDATA_DIR="$WORK/appdata"
BW="$WORK/node_modules/.bin/bw"
$BW config server "$URL" >/dev/null
export BW_SESSION=$($BW login "$EMAIL" "$PASS" --raw)
$BW sync >/dev/null
$BW list items | python3 -c "
import json,sys
items={i['name']:i for i in json.load(sys.stdin)}
assert '- [x] pane' in items['Nota da Tombo']['notes']
assert items['Nota da Tombo']['fields'][0]['name']=='tombo.locked'
assert items['Nota da Tombo']['attachments'][0]['fileName'].endswith('.tink')
assert items['Tiramisù condiviso']['organizationId']
print('bw legge correttamente le note Tombo:', list(items))"
ITEM=$(printf '%s' '{"type":2,"name":"Nota da Bitwarden CLI","notes":"Creata con bw CLI ✓","secureNote":{"type":0}}' | $BW encode)
$BW create item "$ITEM" >/dev/null
$BW logout >/dev/null || true

echo "== 3/3 Tombo: decifratura della nota creata dal client ufficiale"
TOMBO_VW_PHASE=verify ./gradlew :app:testDebugUnitTest --tests '*VaultwardenIntegrationTest*' -q
echo "OK: compatibilità bidirezionale verificata"
