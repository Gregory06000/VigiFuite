#!/usr/bin/env bash
# Construit l'application Android, dans dist/VigiFuite-Android.apk.
#
#   packaging/android/construire.sh 1.0.0
#
# Il faut Go, Java 17 ou plus récent, et le SDK d'Android avec son NDK (ANDROID_HOME).
#
# Android n'accepte une mise à jour que si elle est signée avec la même clé que la
# version installée. Indiquez cette clé avec ANDROID_KEYSTORE (un fichier PKCS12) et
# ANDROID_KEYSTORE_PASSWORD. Sans elle, une clé jetable est créée, pour un essai.
#
# ESSAI=1 produit VigiFuite-Android-essai.apk, que l'on peut examiner avec les outils
# de développement : voir essayer.mjs.
set -euo pipefail
cd "$(dirname "$0")/../.."

version=${1:?indiquez le numéro de version, par exemple 1.0.0}
: "${ANDROID_HOME:?indiquez le dossier du SDK Android}"
sources=packaging/android
version_android() { sed -n "s/.*$1=\"\([0-9]*\)\".*/\1/p" $sources/AndroidManifest.xml; }
minimum=$(version_android minSdkVersion)
cible=$(version_android targetSdkVersion)

# Android compare des nombres entiers : 1.2.3 devient 1020399, et 1.2.3-rc4, qui la
# précède, 1020304.
if [[ ! $version =~ ^([0-9]+)\.([0-9]{1,2})\.([0-9]{1,2})(-(rc([0-9]{1,2}))?.*)?$ ]]; then
	echo "numéro de version invalide : $version" >&2
	exit 1
fi
numero=$((10#${BASH_REMATCH[1]} * 1000000 + 10#${BASH_REMATCH[2]} * 10000 + 10#${BASH_REMATCH[3]} * 100 + 10#${BASH_REMATCH[6]:-99}))

derniere() { find "$ANDROID_HOME/$1" -mindepth 1 -maxdepth 1 -name '[0-9]*' ! -name '*-*' 2>/dev/null | sort -V | tail -1 || true; }
plateforme=$ANDROID_HOME/platforms/android-$cible/android.jar
outils=$(derniere build-tools)
ndk=${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:-$(derniere ndk)}}
compilateurs=$(echo "$ndk"/toolchains/llvm/prebuilt/*/bin)
if [[ ! -e $plateforme || ! -e $outils/aapt2 || ! -e $compilateurs/aarch64-linux-android$minimum-clang ]]; then
	echo "Le SDK de $ANDROID_HOME est incomplet. Installez ce qui manque avec :" >&2
	echo "  sdkmanager 'platforms;android-$cible' 'build-tools;$cible.0.0' 'ndk;27.2.12479018'" >&2
	exit 1
fi

sortie=$PWD/dist/VigiFuite-Android${ESSAI:+-essai}.apk
mkdir -p dist
travail=$(mktemp -d)
trap 'rm -rf "$travail"' EXIT

# Le moteur, pour les téléphones récents, les plus anciens, puis les Chromebook et
# les émulateurs. cgo lui donne accès au DNS du téléphone. L'alignement convient aux
# appareils dont la mémoire est découpée en pages de 16 Ko.
for modele in arm64-v8a:arm64:aarch64-linux-android armeabi-v7a:arm:armv7a-linux-androideabi x86_64:amd64:x86_64-linux-android; do
	IFS=: read -r dossier architecture prefixe <<<"$modele"
	echo "android/$architecture"
	CGO_ENABLED=1 GOOS=android GOARCH=$architecture GOARM=7 CC="$compilateurs/$prefixe$minimum-clang" \
		go build -trimpath -ldflags "-s -w -X main.version=$version -extldflags=-Wl,-z,max-page-size=16384" \
		-o "$travail/lib/$dossier/libvigifuite.so" .
done

# L'écran et ses ressources.
"$outils/aapt2" compile --dir "$sources/res" -o "$travail/res.zip"
"$outils/aapt2" link "$travail/res.zip" -I "$plateforme" --manifest "$sources/AndroidManifest.xml" \
	--version-code $numero --version-name "$version" \
	${ESSAI:+--debug-mode} --java "$travail/gen" -o "$travail/app.apk"
javac --release 11 -encoding UTF-8 -Xlint:all,-options -Werror -classpath "$plateforme" -d "$travail/classes" \
	"$travail"/gen/fr/vigifuite/app/R.java "$sources"/src/*.java
(cd "$travail/classes" && zip -qr ../classes.zip .)
"$outils/d8" --release --min-api $minimum --lib "$plateforme" --output "$travail" "$travail/classes.zip"
(cd "$travail" && zip -qrX app.apk classes.dex lib)
"$outils/zipalign" -f 4 "$travail/app.apk" "$travail/aligne.apk"

if [[ -z ${ANDROID_KEYSTORE:-} ]]; then
	echo "clé jetable : Android refusera de mettre à jour une version installée avec une autre clé"
	ANDROID_KEYSTORE=$travail/essai.p12
	export ANDROID_KEYSTORE_PASSWORD=essai-sans-secret
	keytool -genkeypair -keystore "$ANDROID_KEYSTORE" -storepass "$ANDROID_KEYSTORE_PASSWORD" -alias vigifuite \
		-keyalg RSA -keysize 3072 -validity 10000 -dname "CN=VigiFuite (essai)" 2>/dev/null
fi
"$outils/apksigner" sign --ks "$ANDROID_KEYSTORE" --ks-pass env:ANDROID_KEYSTORE_PASSWORD --out "$sortie" "$travail/aligne.apk"
rm -f "$sortie.idsig"
"$outils/apksigner" verify --print-certs "$sortie" | grep SHA-256
echo "$sortie"
