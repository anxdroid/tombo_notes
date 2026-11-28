#!/usr/bin/env bash
# Genera una CA privata di test e un certificato server valido per localhost, 10.0.2.2
# (emulatore Android) e gli IP LAN di questa macchina. Il file certs/ca.pem va importato
# nell'app ("Importa CA (PEM)") o installato come CA utente sul dispositivo.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p certs
cd certs
if [[ ! -f ca.key ]]; then
  openssl req -x509 -newkey rsa:3072 -nodes -days 3650 -keyout ca.key -out ca.pem \
    -subj "/CN=Tombo Notes Test CA" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"
fi
SAN="DNS:localhost,IP:127.0.0.1,IP:10.0.2.2"
for ip in $(ifconfig 2>/dev/null | awk '/inet / && $2 != "127.0.0.1" {print $2}'); do SAN="$SAN,IP:$ip"; done
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=tombo-vw"
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 825 -out server.crt \
  -extfile <(printf "subjectAltName=%s\nextendedKeyUsage=serverAuth\nkeyUsage=critical,digitalSignature,keyEncipherment" "$SAN")
rm -f server.csr
chmod 644 server.key   # letto dal container Caddy; è una chiave di solo test
echo "Certificato server per: $SAN"
echo "CA da importare nell'app: $(pwd)/ca.pem"
