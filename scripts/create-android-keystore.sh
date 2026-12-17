#!/usr/bin/env bash
set -euo pipefail

KEY_DIR="${HOME}/.config/valise"
KEYSTORE="${KEY_DIR}/release.jks"
PROPS="${KEY_DIR}/keystore.properties"
ALIAS="valise"

mkdir -p "${KEY_DIR}"
chmod 700 "${KEY_DIR}"

if [[ -f "${KEYSTORE}" ]]; then
    echo "Release keystore already exists at ${KEYSTORE}"
    exit 0
fi

PASS="${VALISE_KEYSTORE_PASSWORD:-$(head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 28)}"

keytool -genkeypair \
    -v \
    -keystore "${KEYSTORE}" \
    -storetype PKCS12 \
    -alias "${ALIAS}" \
    -keyalg RSA \
    -keysize 4096 \
    -validity 9125 \
    -storepass "${PASS}" \
    -keypass "${PASS}" \
    -dname "CN=Valise, OU=Personal, O=Valise, C=US"

cat > "${PROPS}" <<EOF
storeFile=${KEYSTORE}
storePassword=${PASS}
keyAlias=${ALIAS}
keyPassword=${PASS}
EOF

chmod 600 "${KEYSTORE}" "${PROPS}"

echo ""
echo "Created persistent Android release keystore:"
echo "  Keystore : ${KEYSTORE}"
echo "  Config   : ${PROPS} (chmod 600)"
echo ""
echo "IMPORTANT: Back up BOTH files to your password manager so future APK updates upgrade seamlessly."
